"""Compare lexical and vector retrieval on the same rule corpus.

Requires a running backend, admin JWT, and an indexed ai_rag_chunk table.
The fact metric checks retrieved evidence, not generated answer accuracy.
"""

import argparse
import json
import os
from pathlib import Path
from urllib.parse import urlencode
from urllib.request import Request, urlopen


def get_hits(base_url, token, mode, question):
    url = f"{base_url.rstrip('/')}/api/admin/ai/rag/{mode}?{urlencode({'query': question})}"
    request = Request(url, headers={"Authorization": f"Bearer {token}"})
    with urlopen(request, timeout=60) as response:
        payload = json.load(response)
    if payload.get("code") != 200:
        raise RuntimeError(f"{mode} failed: {payload.get('msg')}")
    return payload.get("data") or []


def summarize(results):
    total = len(results)
    return {
        "source_hit_at_3": sum(row["source_hit"] for row in results) / total,
        "fact_in_evidence_at_3": sum(row["fact_found"] for row in results) / total,
    }


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--base-url", default="http://localhost:8087")
    parser.add_argument("--output", default="eval/rag_results.json")
    args = parser.parse_args()
    token = os.environ.get("NEXMART_ADMIN_TOKEN")
    if not token:
        parser.error("Set NEXMART_ADMIN_TOKEN to an admin JWT; do not put it in the command line.")
    cases = json.loads(Path(__file__).with_name("rag_questions.json").read_text(encoding="utf-8"))
    rows = []
    for case in cases:
        row = {"question": case["question"], "expected_source": case["source"], "expected_fact": case["fact"]}
        for mode in ("baseline", "search"):
            hits = get_hits(args.base_url, token, mode, case["question"])
            row[mode] = {
                "sources": [hit["chunk"]["title"] for hit in hits],
                "source_hit": any(hit["chunk"]["title"] == case["source"] for hit in hits),
                "fact_found": any(case["fact"] in hit["chunk"]["content"] for hit in hits),
            }
        rows.append(row)
    report = {
        "note": "baseline=lexical matching on the same Markdown corpus; search=DashScope embedding + lexical rerank. Fact metric measures retrieved evidence, not generated answers.",
        "baseline": summarize([row["baseline"] for row in rows]),
        "rag": summarize([row["search"] for row in rows]),
        "cases": rows,
    }
    output = Path(args.output)
    output.parent.mkdir(parents=True, exist_ok=True)
    output.write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding="utf-8")
    print(json.dumps({"baseline": report["baseline"], "rag": report["rag"]}, ensure_ascii=False, indent=2))
    print(f"Per-question results: {output}")


if __name__ == "__main__":
    main()
