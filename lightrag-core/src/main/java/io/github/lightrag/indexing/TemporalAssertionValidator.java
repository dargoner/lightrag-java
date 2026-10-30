package io.github.lightrag.indexing;

import io.github.lightrag.temporal.DocumentValiditySnapshot;
import io.github.lightrag.temporal.extraction.AssertionExtractionContract;
import io.github.lightrag.temporal.extraction.ExtractedAssertion;
import io.github.lightrag.temporal.extraction.NormalizedTime;
import io.github.lightrag.temporal.extraction.TimeNormalizer;
import io.github.lightrag.types.ExtractedRelation;
import io.github.lightrag.types.Span;

import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.Year;
import java.time.YearMonth;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;

/** Binds fact dates to one unambiguous original-text fragment, without storage reads. */
final class TemporalAssertionValidator {
    private static final Pattern EXCLUSIVE_END_QUALIFIER = Pattern.compile(
        "^\\s*(?:[（(]\\s*(?:不含(?:结束日|截止日|当日|该日)?|exclusive|excluding\\s+(?:the\\s+)?end\\s+date)\\s*[）)]|之前|以前|前)",
        Pattern.CASE_INSENSITIVE);
    private static final Pattern EXCLUSIVE_END_SUFFIX = Pattern.compile(
        "(?:[（(]\\s*(?:不含(?:结束日|截止日|当日|该日)?|exclusive|excluding\\s+(?:the\\s+)?end\\s+date)\\s*[）)]|之前|以前|前)\\s*$",
        Pattern.CASE_INSENSITIVE);
    private final TimeNormalizer normalizer = new TimeNormalizer();

    Map<ExtractedRelation, LocatedEvidence> locate(String text, List<ExtractedRelation> relations) {
        Map<ExtractedRelation, LocatedEvidence> located = new IdentityHashMap<>();
        for (ExtractedRelation relation : relations) {
            String quote = relation.evidenceQuote();
            Span span = relation.sourceSpan();
            boolean explicit = span != null && span.matches(text, quote);
            if (explicit) {
                String bounded = text.substring(span.start(), span.end());
                int relative = bounded.indexOf(quote);
                if (bounded.indexOf(quote, relative + 1) >= 0) {
                    // A broad span containing repeated quotes does not identify one occurrence.
                    continue;
                }
                // Model offsets may include context from the neighboring fact. The exact,
                // uniquely located quote is the proof boundary used for overlap and dates.
                int start = span.start() + relative;
                span = new Span(start, start + quote.length());
            } else {
                if (text == null || quote == null || quote.isBlank()) {
                    continue;
                }
                int start = text.indexOf(quote);
                if (start < 0 || text.indexOf(quote, start + 1) >= 0) {
                    continue;
                }
                span = new Span(start, start + quote.length());
            }
            String fragment = text.substring(span.start(), span.end());
            located.put(relation, new LocatedEvidence(fragment, span, explicit, false));
        }
        // Mark both sides; do not let input order choose the assertion that receives a shared date.
        var entries = List.copyOf(located.entrySet());
        for (int i = 0; i < entries.size(); i++) {
            for (int j = i + 1; j < entries.size(); j++) {
                var left = entries.get(i);
                var right = entries.get(j);
                var a = left.getValue();
                var b = right.getValue();
                if (a.span().start() < b.span().end() && b.span().start() < a.span().end()
                    && !(a.explicit() && b.explicit() && !a.span().equals(b.span()))) {
                    located.put(left.getKey(), a.asAmbiguous());
                    located.put(right.getKey(), b.asAmbiguous());
                }
            }
        }
        return located;
    }

    Result validate(ExtractedRelation relation, LocatedEvidence evidence, ExtractedAssertion base,
                    AssertionExtractionContract contract, DocumentValiditySnapshot snapshot, Instant now) {
        boolean supplied = present(relation.validFromText()) || present(relation.validToText());
        if (!supplied || contract.profile(base.relationType()).kind()
            == io.github.lightrag.temporal.TemporalProfileKind.TIMELESS) {
            return new Result(normalizer.normalize(base, contract, snapshot, now), false);
        }
        boolean supported = evidence != null && !evidence.ambiguous()
            && supportedDate(relation.validFromText(), relation.validFromQuote(), evidence.quote())
            && supportedDate(relation.validToText(), relation.validToQuote(), evidence.quote());
        if (supported) {
            String end = retainEndQualifier(relation.validToText(), relation.validToQuote(), evidence.quote());
            String endQuote = retainEndQualifier(relation.validToQuote(), relation.validToQuote(), evidence.quote());
            NormalizedTime proposed = normalize(base, contract, snapshot, now,
                relation.validFromText(), end);
            NormalizedTime quoted = normalize(base, contract, snapshot, now,
                relation.validFromQuote(), endQuote);
            if (!proposed.timeUnknown() && Objects.equals(proposed.textValidFrom(), quoted.textValidFrom())
                && Objects.equals(proposed.textValidTo(), quoted.textValidTo())) {
                return new Result(proposed, false);
            }
        }
        // The base has no raw dates: unsupported input cannot be parsed again downstream.
        return new Result(normalizer.normalize(base, contract, snapshot, now), true);
    }

    private static String retainEndQualifier(String value, String quote, String fragment) {
        if (!present(value) || EXCLUSIVE_END_SUFFIX.matcher(value).find()) {
            return value;
        }
        if (!present(quote)) {
            return value;
        }
        // The verbatim date quote may carry the boundary qualifier itself, e.g. "至2026年7月1日（不含结束日）".
        if (EXCLUSIVE_END_SUFFIX.matcher(quote).find()) {
            return value + " (exclusive)";
        }
        int offset = fragment.indexOf(quote);
        if (offset < 0 || fragment.indexOf(quote, offset + quote.length()) >= 0) {
            return value;
        }
        // Only the qualifier immediately following the verified end-date quote belongs to this bound.
        var qualifier = EXCLUSIVE_END_QUALIFIER.matcher(fragment.substring(offset + quote.length()));
        return qualifier.find() ? value + " (exclusive)" : value;
    }

    private NormalizedTime normalize(ExtractedAssertion base, AssertionExtractionContract contract,
                                     DocumentValiditySnapshot snapshot, Instant now, String from, String to) {
        // Keep all contract decisions in the SDK's single temporal normalizer.
        ExtractedAssertion dated = ExtractedAssertion.builder()
            .relationType(base.relationType())
            .subject(base.subjectEntityId(), base.subjectEntityType())
            .object(base.objectEntityId(), base.objectEntityType())
            .validFromText(from).validToText(to)
            .timeZone(base.timeZone()).referenceTime(base.referenceTime()).build();
        return normalizer.normalize(dated, contract, snapshot, now);
    }

    private static boolean supportedDate(String value, String quote, String fragment) {
        return !present(value) || present(quote) && fragment.contains(quote)
            && absoluteDate(value) && absoluteDate(quote);
    }

    private static boolean absoluteDate(String value) {
        String text = TimeNormalizer.stripEndBoundaryQualifier(value)
            .replaceAll("\\s+", "")
            // 引号是原文片段，日期两侧允许出现“自…起/至…”等语句性装饰，日期本身仍须是绝对表达。
            .replaceFirst("^(?:自|从|于|在|截至|截止至|截止|至|到)", "")
            .replaceFirst("(?:起|为止|止)$", "");
        if (text.matches("\\d{4}年")) {
            text = text.substring(0, 4);
        }
        try {
            if (text.contains("T")) {
                OffsetDateTime.parse(text);
            } else if (text.matches("\\d{4}")) {
                Year.parse(text);
            } else {
                String normalized = text.replace("年", "-").replace("月", "-")
                    .replace("日", "").replace("号", "").replaceAll("-$", "");
                String[] parts = normalized.split("-", -1);
                if (parts.length == 2) {
                    YearMonth.of(Integer.parseInt(parts[0]), Integer.parseInt(parts[1]));
                } else if (parts.length == 3) {
                    LocalDate.of(Integer.parseInt(parts[0]), Integer.parseInt(parts[1]), Integer.parseInt(parts[2]));
                } else {
                    return false;
                }
            }
            return true;
        } catch (java.time.DateTimeException | NumberFormatException invalid) {
            return false;
        }
    }

    private static boolean present(String value) {
        return value != null && !value.isBlank();
    }

    record LocatedEvidence(String quote, Span span, boolean explicit, boolean ambiguous) {
        LocatedEvidence asAmbiguous() { return new LocatedEvidence(quote, span, explicit, true); }
    }

    record Result(NormalizedTime time, boolean unsupported) {}
}
