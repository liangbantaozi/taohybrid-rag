"""Summarize offline retrieval and answer decisions without calling a model."""

import argparse
import json
from pathlib import Path

STRATA = ("exact", "paraphrase", "multi_hop")
STRATEGIES = ("bm25", "vector", "hybrid")
MODES = ("direct", "rewrite", "rewrite_abstain")


def chunk_ids(items):
    if not isinstance(items, list):
        raise ValueError("Chunk identities must be an array")
    chunks = []
    for item in items:
        if (
            not isinstance(item, list)
            or len(item) != 2
            or not isinstance(item[0], str)
            or not item[0].strip()
            or type(item[1]) is not int
            or item[1] < 0
        ):
            raise ValueError("Each chunk identity must be [nonempty file ID, nonnegative integer chunk ID]")
        chunks.append(tuple(item))
    return chunks


def load_questions(payload):
    top_k = payload["topK"]
    if type(top_k) is not int or top_k < 1:
        raise ValueError("topK must be a positive integer")
    raw_questions = payload["questions"]
    if not isinstance(raw_questions, list) or not raw_questions:
        raise ValueError("questions must be a nonempty array")

    questions = []
    identifiers = set()
    for question in raw_questions:
        question_id = question["id"]
        if not isinstance(question_id, str) or not question_id.strip() or question_id in identifiers:
            raise ValueError("Each question needs a unique nonempty id")
        identifiers.add(question_id)
        if question["stratum"] not in STRATA or type(question["answerable"]) is not bool:
            raise ValueError("Each question needs a recognized stratum and boolean answerable status")
        required = chunk_ids(question["required"])
        if len(required) != len(set(required)) or bool(required) != question["answerable"]:
            raise ValueError("Required chunks must be distinct and present exactly for answerable questions")
        if set(question["retrieved"]) != set(STRATEGIES) or set(question["decisions"]) != set(MODES):
            raise ValueError("Each question needs every retrieval strategy and decision mode")
        if any(decision not in ("answer", "abstain") for decision in question["decisions"].values()):
            raise ValueError("Decisions must be answer or abstain")

        questions.append({
            "stratum": question["stratum"],
            "required": set(required),
            # Duplicate hits occupy a rank, but count at most once as evidence.
            "retrieved": {
                strategy: set(chunk_ids(question["retrieved"][strategy])[:top_k])
                for strategy in STRATEGIES
            },
            "decisions": question["decisions"],
        })
    return top_k, questions


def rate(numerator, denominator):
    return {
        "numerator": numerator,
        "denominator": denominator,
        "rate": numerator / denominator if denominator else None,
    }


def summarize(questions):
    answerable = [question for question in questions if question["required"]]
    unanswerable = [question for question in questions if not question["required"]]
    retrieval = {}
    for strategy in STRATEGIES:
        totals = [len(question["required"]) for question in answerable]
        matches = [
            len(question["required"] & question["retrieved"][strategy])
            for question in answerable
        ]
        per_question_recall = [match / total for match, total in zip(matches, totals)]
        retrieval[strategy] = {
            "chunk_recall": rate(sum(matches), sum(totals)),
            "macro_recall": rate(sum(per_question_recall), len(answerable)),
            "complete_evidence": rate(sum(match == total for match, total in zip(matches, totals)), len(answerable)),
        }

    decisions = {
        mode: {
            "wrong_answer_unanswerable": rate(
                sum(question["decisions"][mode] == "answer" for question in unanswerable),
                len(unanswerable),
            ),
            "false_abstention_answerable": rate(
                sum(question["decisions"][mode] == "abstain" for question in answerable),
                len(answerable),
            ),
        }
        for mode in MODES
    }
    return {"questions": len(questions), "retrieval": retrieval, "decisions": decisions}


def evaluate(payload):
    top_k, questions = load_questions(payload)
    return {
        "topK": top_k,
        "overall": summarize(questions),
        "by_stratum": {
            stratum: summarize([question for question in questions if question["stratum"] == stratum])
            for stratum in STRATA
        },
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("input", type=Path, help="JSON file with fixed retrieval outputs and decisions")
    args = parser.parse_args()
    try:
        with args.input.open(encoding="utf-8") as source:
            report = evaluate(json.load(source))
    except (OSError, ValueError, TypeError, KeyError, AttributeError) as error:
        parser.exit(2, f"Cannot evaluate input: {error}\n")
    print(json.dumps(report, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
