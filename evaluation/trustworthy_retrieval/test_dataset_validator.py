import copy
import unittest

from dataset_validator import validate

CORPUS = {"R01": "单位应当自设立之日起30日内办理缴存登记。缴存比例不低于5%且不高于12%。"}


def base_case(case_id="C-01", **overrides):
    case = {
        "caseId": case_id,
        "split": "dev",
        "family": "F1",
        "categories": ["single_span"],
        "query": f"问题 {case_id}",
        "expectedAnswer": "30日",
        "requiredFacts": ["30日"],
        "acceptableSources": [{"corpusId": "R01", "clause": "第十条",
                               "quote": "单位应当自设立之日起30日内办理缴存登记"}],
        "docScope": ["R01"],
        "asOf": None,
        "knownAsOf": None,
        "timeZone": "Asia/Shanghai",
        "answerable": True,
    }
    case.update(overrides)
    return case


def macro_cases():
    """Eight cases in each of the six buckets; families are isolated per split."""
    cases = []
    buckets = [["single_span"], ["cross_document"],
               ["temporal_point"], ["doc_vs_relation_time"],
               ["missing_time"], ["unanswerable"]]
    for bucket_index, categories in enumerate(buckets):
        for item in range(8):
            split = "dev" if item < 4 else "holdout"
            unanswerable = categories == ["unanswerable"]
            cases.append(base_case(
                f"B{bucket_index}-{item}",
                split=split,
                family=f"F{bucket_index}-{split}",
                categories=categories,
                query=f"第{bucket_index}类第{item}题",
                answerable=not unanswerable,
                expectedAnswer="" if unanswerable else "30日",
                requiredFacts=[] if unanswerable else ["30日"],
                acceptableSources=[] if unanswerable else [
                    {"corpusId": "R01", "clause": "第十条",
                     "quote": "单位应当自设立之日起30日内办理缴存登记"}],
                unknownBasis="corpus_does_not_state" if unanswerable else None,
            ))
    return cases


class ValidatorTests(unittest.TestCase):
    def test_baseline_passes(self):
        report = validate(macro_cases(), CORPUS, min_cases=48, min_per_category=8)
        self.assertTrue(report["ok"], report["errors"])

    def test_duplicate_case_id(self):
        cases = macro_cases()
        cases.append(copy.deepcopy(cases[0]))
        report = validate(cases, CORPUS, min_cases=48, min_per_category=8)
        self.assertTrue(any("duplicate caseId" in error for error in report["errors"]))

    def test_duplicate_query(self):
        cases = macro_cases()
        cases[1]["query"] = cases[0]["query"]
        report = validate(cases, CORPUS, min_cases=48, min_per_category=8)
        self.assertTrue(any("duplicate query" in error for error in report["errors"]))

    def test_family_leaking_across_splits(self):
        cases = macro_cases()
        cases[5]["family"] = cases[0]["family"]
        report = validate(cases, CORPUS, min_cases=48, min_per_category=8)
        self.assertTrue(any("leaks across splits" in error for error in report["errors"]))

    def test_category_below_target(self):
        cases = [case for case in macro_cases()
                 if case["categories"] != ["missing_time"]]
        report = validate(cases, CORPUS, min_cases=40, min_per_category=8)
        self.assertTrue(any("missing_time" in error for error in report["errors"]))

    def test_quote_not_in_corpus(self):
        cases = macro_cases()
        cases[0]["acceptableSources"][0]["quote"] = "文件中不存在的一句话"
        report = validate(cases, CORPUS, min_cases=48, min_per_category=8)
        self.assertTrue(any("quote not found" in error for error in report["errors"]))

    def test_source_outside_doc_scope(self):
        cases = macro_cases()
        cases[0]["docScope"] = ["R02"]
        report = validate(cases, CORPUS, min_cases=48, min_per_category=8)
        self.assertTrue(any("outside docScope" in error for error in report["errors"]))

    def test_unanswerable_requires_basis(self):
        cases = macro_cases()
        cases[0] = base_case("X-1", categories=["unanswerable"], answerable=False,
                             expectedAnswer="", requiredFacts=[], acceptableSources=[])
        report = validate(cases, CORPUS, min_cases=48, min_per_category=8)
        self.assertTrue(any("must record unknownBasis" in error for error in report["errors"]))

    def test_invalid_iso_date(self):
        cases = macro_cases()
        cases[0]["asOf"] = "2026-13-40"
        report = validate(cases, CORPUS, min_cases=48, min_per_category=8)
        self.assertTrue(any("not an ISO date" in error for error in report["errors"]))

    def test_split_gap_is_reported_not_fatal(self):
        cases = macro_cases()
        for index, case in enumerate(cases):
            if case["split"] == "dev" and index % 6:
                case["split"] = "holdout"
                case["family"] = case["family"].replace("-dev", "-moved")
        report = validate(cases, CORPUS, min_cases=40, min_per_category=2)
        self.assertTrue(report["ok"], report["errors"])
        self.assertTrue(any("dev split" in gap for gap in report["gaps"]))


if __name__ == "__main__":
    unittest.main()
