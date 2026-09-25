"""Live DashScope embedding evaluation without a running NexMart backend.

For the current rule document, each chapter fits in one Java RAG chunk.
Requires requests and PyYAML; reads the ignored prod config if the key is not in env.
"""

import argparse
import csv
import json
import math
import os
import re
from pathlib import Path

import requests
import yaml


ROOT = Path(__file__).resolve().parent.parent
MODEL = "text-embedding-v4"


def key():
    value = os.environ.get("DASHSCOPE_API_KEY", "").strip()
    if value:
        return value
    config = yaml.safe_load((ROOT / "src/main/resources/application-prod.yml").read_text(encoding="utf-8-sig"))
    return config["nexmart"]["rag"]["dashscope"]["api-key"]


def deepseek_key():
    value = os.environ.get("DEEPSEEK_API_KEY", "").strip()
    if value:
        return value
    config = yaml.safe_load((ROOT / "src/main/resources/application-prod.yml").read_text(encoding="utf-8-sig"))
    return config["spring"]["ai"]["openai"]["api-key"]


def answer(question, passages, api_key):
    context = "\n".join(f"[{index}] {title}：{content}"
                        for index, (_, title, content) in enumerate(passages, start=1))
    response = requests.post(
        "https://api.deepseek.com/chat/completions",
        headers={"Authorization": f"Bearer {api_key}"},
        json={
            "model": "deepseek-chat",
            "messages": [
                {"role": "system", "content": "你是 NexMart 商城客服 Nex。只根据给出的商城规则回答，不得猜测订单、库存等实时信息。回答简洁，不超过150字。没有依据就说明无法确认。"},
                {"role": "user", "content": f"{question}\n\n【知识库资料】\n{context}" if context else question},
            ],
            "temperature": 0,
            "max_tokens": 200,
        },
        timeout=60,
    )
    response.raise_for_status()
    return response.json()["choices"][0]["message"]["content"].strip()


def embed(texts, api_key):
    vectors = []
    for start in range(0, len(texts), 10):
        batch = texts[start:start + 10]
        response = requests.post(
            "https://dashscope.aliyuncs.com/compatible-mode/v1/embeddings",
            headers={"Authorization": f"Bearer {api_key}"},
            json={"model": MODEL, "input": batch, "dimensions": 1024},
            timeout=60,
        )
        response.raise_for_status()
        items = sorted(response.json()["data"], key=lambda item: item["index"])
        if len(items) != len(batch) or any(item["index"] != i or len(item["embedding"]) != 1024 for i, item in enumerate(items)):
            raise ValueError("Invalid DashScope embedding response")
        vectors.extend(item["embedding"] for item in items)
    return vectors


def lexical(question, title, content):
    normalized = re.sub(r"[\s，。！？、,.!?]", "", question).lower()
    if len(normalized) < 2:
        return 0.0
    title, content = title.lower(), content.lower()
    matches = 0
    for index in range(len(normalized) - 1):
        pair = normalized[index:index + 2]
        matches += 3 if pair in title else 1 if pair in content else 0
    return min(1.0, matches / (len(normalized) - 1))


def cosine(a, b):
    dot = sum(x * y for x, y in zip(a, b))
    norm_a = sum(x * x for x in a)
    norm_b = sum(y * y for y in b)
    return dot / math.sqrt(norm_a * norm_b) if norm_a and norm_b else 0.0


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--answers", action="store_true", help="Also query DeepSeek for both retrieval contexts")
    args = parser.parse_args()
    markdown = (ROOT / "src/main/resources/rag/nexmart-rules.md").read_text(encoding="utf-8")
    sections = []
    for part in re.split(r"(?m)^## ", markdown)[1:]:
        title, _, content = part.partition("\n")
        sections.append((title.strip(), content.strip()))
    if any(len(content) > 400 for _, content in sections):
        raise ValueError("A section exceeds one Java RAG chunk; use the backend evaluator")
    cases = json.loads((ROOT / "eval/rag_questions.json").read_text(encoding="utf-8"))
    vectors = embed([title + "\n" + content for title, content in sections]
                    + [case["question"].strip() for case in cases], key())
    rows = []
    for q_index, case in enumerate(cases):
        row = {"question": case["question"], "expected_source": case["source"], "expected_fact": case["fact"]}
        for mode in ("baseline", "rag"):
            ranked = []
            for s_index, (title, content) in enumerate(sections):
                word_score = lexical(case["question"], title, content)
                score = word_score if mode == "baseline" else (
                    0.8 * max(0, cosine(vectors[len(sections) + q_index], vectors[s_index])) + 0.2 * word_score
                )
                meets_threshold = score > 0 if mode == "baseline" else score >= 0.45
                if meets_threshold:
                    ranked.append((score, title, content))
            ranked.sort(key=lambda item: item[0], reverse=True)
            top = ranked[:3]
            row[mode] = {
                "sources": [title for _, title, _ in top],
                "source_hit": any(title == case["source"] for _, title, _ in top),
                "fact_found": any(case["fact"] in content for _, _, content in top),
            }
            if args.answers:
                row[mode]["answer"] = answer(case["question"], top, deepseek_key())
                if mode == "rag" and top:
                    row[mode]["answer"] += "\n\n参考来源：" + "；".join(
                        f"[{index}] {title}（rag/nexmart-rules.md#{title}）"
                        for index, (_, title, _) in enumerate(top, start=1)
                    )
        rows.append(row)
    summary = {mode: {
        "source_hit_at_3": sum(row[mode]["source_hit"] for row in rows) / len(rows),
        "fact_in_evidence_at_3": sum(row[mode]["fact_found"] for row in rows) / len(rows),
    } for mode in ("baseline", "rag")}
    result = {
        "note": "Live DashScope embeddings with in-memory Java-equivalent ranking; generated answer quality and database integration are not measured.",
        **summary,
        "cases": rows,
    }
    output = ROOT / "eval/rag_offline_results.json"
    output.write_text(json.dumps(result, ensure_ascii=False, indent=2), encoding="utf-8")
    if args.answers:
        review_path = ROOT / "eval/answer_review_generated.csv"
        with review_path.open("w", encoding="utf-8-sig", newline="") as stream:
            writer = csv.writer(stream)
            writer.writerow(["question", "expected_source", "expected_fact", "before_answer", "after_answer",
                             "before_fact_correct", "after_fact_correct", "after_citation_supports_answer", "notes"])
            for row in rows:
                writer.writerow([row["question"], row["expected_source"], row["expected_fact"],
                                 row["baseline"]["answer"], row["rag"]["answer"], "", "", "", ""])
        print(f"Answer review sheet: {review_path}")
    print(json.dumps(summary, ensure_ascii=False, indent=2))
    print(f"Per-question results: {output}")


if __name__ == "__main__":
    main()
