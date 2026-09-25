"""Small live regression set for the Java intent classifier prompt."""

import json
import os
import re
from pathlib import Path

import requests
import yaml


ROOT = Path(__file__).resolve().parent.parent


def main():
    source = (ROOT / "src/main/java/com/nex/nexmart/service/ai/AiIntentClassifier.java").read_text(encoding="utf-8")
    match = re.search(r'private static final String PROMPT = """(.*?)""";', source, re.S)
    if match is None:
        raise RuntimeError("Cannot locate classifier prompt")
    prompt = match.group(1)
    config = yaml.safe_load((ROOT / "src/main/resources/application-prod.yml").read_text(encoding="utf-8-sig"))
    api_key = os.environ.get("DEEPSEEK_API_KEY") or config["spring"]["ai"]["openai"]["api-key"]
    cases = json.loads((ROOT / "eval/intent_cases.json").read_text(encoding="utf-8"))
    rows = []
    for case in cases:
        history = "\n".join(case["history"]) if case["history"] else "（无）"
        response = requests.post(
            "https://api.deepseek.com/chat/completions",
            headers={"Authorization": f"Bearer {api_key}"},
            json={"model": "deepseek-chat", "temperature": 0, "max_tokens": 160,
                  "messages": [{"role": "system", "content": prompt},
                               {"role": "user", "content": f"最近对话：\n{history}\n本轮用户：{case['question']}"}]},
            timeout=30,
        )
        response.raise_for_status()
        raw = response.json()["choices"][0]["message"]["content"].strip()
        raw = re.sub(r"^```(?:json)?\s*|\s*```$", "", raw).strip()
        actual = json.loads(raw)
        passed = (set(actual.get("intents", [])) == set(case["intents"])
                  and actual.get("knowledgeNeeded") is case["knowledgeNeeded"]
                  and (not case.get("orderNo") or actual.get("orderNo") == case["orderNo"])
                  and (not case.get("keywordRequired") or bool(actual.get("keyword"))))
        rows.append({"question": case["question"], "expected": case, "actual": actual, "passed": passed})
    result = {"passed": sum(row["passed"] for row in rows), "total": len(rows), "cases": rows}
    output = ROOT / "eval/intent_results.json"
    output.write_text(json.dumps(result, ensure_ascii=False, indent=2), encoding="utf-8")
    print(f"Intent cases: {result['passed']}/{result['total']} passed. Details: {output}")
    if result["passed"] != result["total"]:
        raise SystemExit(1)


if __name__ == "__main__":
    main()
