import math
import unittest

from metrics import (
    contains_quote,
    doc_recall_at_k,
    mrr_at_k,
    ndcg_at_k,
    normalize,
    percentile,
    recall_at_k,
    refusal_scores,
)


class RecallTests(unittest.TestCase):
    def test_failed_case_stays_in_denominator(self):
        # Two required facts, one retrieved: the caller adds the failed case as
        # [False, False], so the mean over both cases reflects the failure.
        good = recall_at_k([True, True], 2, 10)
        failed = recall_at_k([False, False], 2, 10)
        self.assertEqual((good + failed) / 2, 0.5)

    def test_recall_is_capped_at_one(self):
        self.assertEqual(recall_at_k([True, True, True], 2, 10), 1.0)

    def test_zero_relevant_is_not_a_perfect_score(self):
        self.assertEqual(recall_at_k([], 0, 10), 0.0)


class DocRecallTests(unittest.TestCase):
    def test_counts_distinct_documents(self):
        self.assertEqual(doc_recall_at_k(["R01", "R01", "R02"], {"R01", "R02"}, 10), 1.0)

    def test_respects_cutoff(self):
        self.assertEqual(doc_recall_at_k(["R01", "R02"], {"R01", "R02"}, 1), 0.5)


class RankingTests(unittest.TestCase):
    def test_mrr_uses_first_hit(self):
        self.assertEqual(mrr_at_k([False, True, True], 10), 0.5)

    def test_mrr_zero_when_absent(self):
        self.assertEqual(mrr_at_k([False, False], 10), 0.0)

    def test_ndcg_perfect_ranking(self):
        self.assertAlmostEqual(ndcg_at_k([True, True], 2, 10), 1.0)

    def test_ndcg_penalises_late_hits(self):
        value = ndcg_at_k([False, True], 2, 10)
        ideal = 1.0 + 1.0 / math.log2(3)
        self.assertAlmostEqual(value, (1.0 / math.log2(3)) / ideal)

    def test_ndcg_ideal_capped_by_k(self):
        self.assertAlmostEqual(ndcg_at_k([True] * 10, 20, 10), 1.0)

    def test_ndcg_duplicate_hits_do_not_exceed_one(self):
        # Parent and child chunk carrying the same gold quote earn gain once.
        self.assertAlmostEqual(ndcg_at_k([True, True, True], 1, 10), 1.0)


class RefusalTests(unittest.TestCase):
    def test_recall_and_precision(self):
        scores = refusal_scores([True, False, True, False], [False, False, True, True])
        self.assertEqual(scores["refusalRecall"], 0.5)
        self.assertEqual(scores["refusalPrecision"], 0.5)
        self.assertEqual(scores["falseRefusalCount"], 1)
        self.assertEqual(scores["unanswerableCount"], 2)

    def test_no_unanswerable_question_reports_none(self):
        scores = refusal_scores([False, False], [True, True])
        self.assertIsNone(scores["refusalRecall"])
        self.assertEqual(scores["falseRefusalCount"], 0)


class PercentileTests(unittest.TestCase):
    def test_interpolates(self):
        self.assertAlmostEqual(percentile([10, 20], 0.5), 15.0)

    def test_single_value(self):
        self.assertEqual(percentile([7], 0.95), 7)

    def test_empty(self):
        self.assertIsNone(percentile([], 0.5))


class TextTests(unittest.TestCase):
    def test_normalize_strips_all_whitespace(self):
        self.assertEqual(normalize(" 甲 \n 乙\t丙 "), "甲乙丙")

    def test_contains_quote_ignores_line_breaks(self):
        self.assertTrue(contains_quote("单位应当\n自设立之日起30日内", "单位应当自设立之日起30日内"))

    def test_empty_quote_never_matches(self):
        self.assertFalse(contains_quote("any text", "  "))


if __name__ == "__main__":
    unittest.main()
