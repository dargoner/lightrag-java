package io.github.lightrag.temporal.extraction;

import io.github.lightrag.temporal.DocumentValiditySnapshot;
import io.github.lightrag.temporal.TemporalDiagnostics;
import io.github.lightrag.temporal.TemporalIntervals;
import io.github.lightrag.temporal.TemporalProfile;
import io.github.lightrag.temporal.TemporalProfileKind;
import io.github.lightrag.temporal.TimeInterval;
import io.github.lightrag.temporal.TimeKind;
import io.github.lightrag.temporal.TimePrecision;
import io.github.lightrag.temporal.ValidityRequirement;
import io.github.lightrag.temporal.ValiditySource;

import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Deterministic Java-side temporal normalization. The LLM only supplies expressions.
 */
public final class TimeNormalizer {

    private static final Pattern ISO_DATE = Pattern.compile("(\\d{4})-(\\d{1,2})(?:-(\\d{1,2}))?");
    private static final Pattern CN_DATE = Pattern.compile(
        "(\\d{4})\\s*年(?:\\s*(\\d{1,2})\\s*月(?:\\s*(\\d{1,2})\\s*[日号]?)?)?"
    );
    private static final Pattern BARE_YEAR = Pattern.compile("(?<!\\d)(\\d{4})(?!\\d)");
    private static final Pattern RELATIVE = Pattern.compile(
        "(\\d+|[一二三四五六七八九十两]+)\\s*(年|个月|月|天|日|周|星期)\\s*内"
    );
    private static final Pattern OPEN_END = Pattern.compile(
        "至今|迄今|目前|现在|长期有效|长期|无固定期限|ongoing|present|now",
        Pattern.CASE_INSENSITIVE
    );
    private static final Pattern RANGE_SEPARATOR = Pattern.compile("至|到|~|～|—|–");
    private static final String DEFAULT_ZONE = "UTC";
    private static final Pattern EXCLUSIVE_END = Pattern.compile(
        "(?:[（(]\\s*(?:不含(?:结束日|截止日|当日|该日)?|exclusive|excluding\\s+(?:the\\s+)?end\\s+date)\\s*[）)]|之前|以前|前)\\s*$",
        Pattern.CASE_INSENSITIVE
    );

    public NormalizedTime normalize(
        ExtractedAssertion assertion,
        AssertionExtractionContract contract,
        DocumentValiditySnapshot documentValidity,
        Instant recordedAt
    ) {
        Objects.requireNonNull(assertion, "assertion");
        Objects.requireNonNull(contract, "contract");
        Objects.requireNonNull(recordedAt, "recordedAt");

        List<ExtractionDiagnostic> diagnostics = new ArrayList<>();
        TemporalProfile profile = contract.profile(assertion.relationType());
        String zoneText = assertion.timeZone() != null
            ? assertion.timeZone()
            : documentValidity != null && documentValidity.timeZone() != null
                ? documentValidity.timeZone()
                : DEFAULT_ZONE;
        ZoneId zone = resolveZone(zoneText, diagnostics);
        String zoneId = zone.getId();

        ValiditySource source = profile.validitySource();
        if (assertion.validitySource() != null && assertion.validitySource() != source) {
            diagnostics.add(ExtractionDiagnostic.of(
                TemporalDiagnostics.EXTRACTION_VALIDITY_SOURCE_IGNORED,
                "extracted validity source " + assertion.validitySource()
                    + " is ignored; the ontology contract declares " + source
            ));
        }

        if (profile.kind() == TemporalProfileKind.TIMELESS) {
            return new NormalizedTime(
                null, null, null, null, TimeKind.TIMELESS, TimePrecision.UNKNOWN,
                zoneId, false, ValiditySource.ASSERTION_ONLY, null, diagnostics
            );
        }

        if (!source.isSupportedInFirstRelease()) {
            diagnostics.add(ExtractionDiagnostic.of(
                TemporalDiagnostics.UNSUPPORTED_VALIDITY_SOURCE,
                "validity source " + source + " is not supported in the first release"
            ));
            return new NormalizedTime(
                null, null, null, null, resolvedKind(assertion, profile, diagnostics),
                TimePrecision.UNKNOWN, zoneId, true, source, documentValidity, diagnostics
            );
        }

        if (source == ValiditySource.DOCUMENT_ONLY) {
            return normalizeDocumentOnly(assertion, profile, documentValidity, zone, zoneId, diagnostics);
        }

        return normalizeAssertionTime(assertion, profile, source, zone, zoneId, diagnostics);
    }

    public NormalizedTime normalize(
        ExtractedAssertion assertion,
        AssertionExtractionContract contract,
        Instant recordedAt
    ) {
        return normalize(assertion, contract, null, recordedAt);
    }

    private NormalizedTime normalizeAssertionTime(
        ExtractedAssertion assertion,
        TemporalProfile profile,
        ValiditySource source,
        ZoneId zone,
        String zoneId,
        List<ExtractionDiagnostic> diagnostics
    ) {
        TimeKind kind = resolvedKind(assertion, profile, diagnostics);
        ParsedWindow window = parseWindow(assertion, zone, diagnostics);
        Instant validFrom = window.from();
        Instant validTo = window.to();
        Instant textFrom = window.textFrom();
        Instant textTo = window.textTo();
        TimePrecision precision = window.precision();
        boolean unknown = window.unknown();

        if (kind == TimeKind.EVENT) {
            Instant anchor = textFrom != null ? textFrom : textTo;
            if (anchor == null) {
                unknown = true;
            } else {
                TimePrecision eventPrecision = precision == TimePrecision.UNKNOWN
                    ? profile.defaultPrecision()
                    : precision;
                if (eventPrecision == TimePrecision.UNKNOWN) {
                    eventPrecision = TimePrecision.DAY;
                }
                TimeInterval bucket = TemporalIntervals.bucket(anchor, eventPrecision, zone);
                validFrom = bucket.from();
                validTo = bucket.to();
                textFrom = validFrom;
                textTo = validTo;
                precision = eventPrecision;
                unknown = false;
            }
        } else if (!unknown && validFrom == null) {
            unknown = true;
        }

        if (!unknown && validTo != null && !validFrom.isBefore(validTo)) {
            diagnostics.add(ExtractionDiagnostic.of(
                ExtractionDiagnostic.EXTRACTION_TIME_RANGE_INVALID,
                "validFrom " + validFrom + " must be before validTo " + validTo
            ));
            unknown = true;
        }

        if (unknown) {
            validFrom = null;
            validTo = null;
            precision = TimePrecision.UNKNOWN;
            if (profile.validity() == ValidityRequirement.REQUIRED) {
                diagnostics.add(ExtractionDiagnostic.of(
                    TemporalDiagnostics.EXTRACTION_TIME_REQUIRED,
                    "relation " + assertion.relationType() + " requires a valid time"
                ));
            }
        }

        return new NormalizedTime(
            validFrom, validTo, textFrom, textTo, kind, precision, zoneId,
            unknown, source, null, diagnostics
        );
    }

    private NormalizedTime normalizeDocumentOnly(
        ExtractedAssertion assertion,
        TemporalProfile profile,
        DocumentValiditySnapshot snapshot,
        ZoneId zone,
        String zoneId,
        List<ExtractionDiagnostic> diagnostics
    ) {
        ParsedWindow text = parseWindow(assertion, zone, new ArrayList<>());
        Instant textFrom = text.textFrom();
        Instant textTo = text.textTo();
        TimeKind kind = profile.defaultKind();

        boolean missing = snapshot == null
            || snapshot.validityUnknown()
            || snapshot.inForceWindows().isEmpty();
        if (missing) {
            diagnostics.add(ExtractionDiagnostic.of(
                TemporalDiagnostics.DOCUMENT_VALIDITY_MISSING,
                "document validity is unavailable for " + assertion.relationType()
            ));
            if (profile.validity() == ValidityRequirement.REQUIRED) {
                diagnostics.add(ExtractionDiagnostic.of(
                    TemporalDiagnostics.EXTRACTION_TIME_REQUIRED,
                    "relation " + assertion.relationType() + " requires a document validity window"
                ));
            }
            return new NormalizedTime(
                null, null, textFrom, textTo, kind,
                profile.defaultPrecision(), zoneId, true,
                ValiditySource.DOCUMENT_ONLY, snapshot, diagnostics
            );
        }

        Instant from = TemporalIntervals.earliestFrom(snapshot.inForceWindows());
        boolean openEnded = false;
        Instant to = null;
        for (TimeInterval window : snapshot.inForceWindows()) {
            if (window.to() == null) {
                openEnded = true;
            } else if (to == null || window.to().isAfter(to)) {
                to = window.to();
            }
        }
        if (openEnded) {
            to = null;
        }

        TimePrecision precision = snapshot.precision() != TimePrecision.UNKNOWN
            ? snapshot.precision()
            : text.precision() != TimePrecision.UNKNOWN ? text.precision() : profile.defaultPrecision();

        boolean textDiffers = (textFrom != null && !textFrom.equals(from))
            || (textTo != null && !textTo.equals(to));
        if (textDiffers) {
            diagnostics.add(ExtractionDiagnostic.of(
                TemporalDiagnostics.TEXT_TIME_IGNORED_BY_DOCUMENT_SCOPE,
                "text time is stored for audit but the document window governs validity"
            ));
        }

        return new NormalizedTime(
            from, to, textFrom, textTo, kind, precision, zoneId,
            false, ValiditySource.DOCUMENT_ONLY, snapshot, diagnostics
        );
    }

    private TimeKind resolvedKind(
        ExtractedAssertion assertion,
        TemporalProfile profile,
        List<ExtractionDiagnostic> diagnostics
    ) {
        TimeKind requested = assertion.timeKind() != null ? assertion.timeKind() : profile.defaultKind();
        if (!profile.allowedKinds().contains(requested)) {
            diagnostics.add(ExtractionDiagnostic.of(
                ExtractionDiagnostic.EXTRACTION_PROFILE_KIND_MISMATCH,
                "time kind " + requested + " is not allowed by profile " + profile.kind()
            ));
            return profile.defaultKind();
        }
        return requested;
    }

    private ParsedWindow parseWindow(
        ExtractedAssertion assertion,
        ZoneId zone,
        List<ExtractionDiagnostic> diagnostics
    ) {
        String fromText = assertion.validFromText();
        String toText = assertion.validToText();
        Instant reference = assertion.referenceTime();

        Instant from = null;
        Instant to = null;
        Instant textFrom = null;
        Instant textTo = null;
        TimePrecision precision = TimePrecision.UNKNOWN;
        boolean unknown = false;
        boolean reported = false;

        if (fromText != null) {
            Matcher relative = RELATIVE.matcher(fromText);
            if (relative.find()) {
                if (reference == null) {
                    diagnostics.add(ExtractionDiagnostic.of(
                        ExtractionDiagnostic.EXTRACTION_TIME_UNPARSED,
                        "relative expression requires referenceTime: " + fromText
                    ));
                    return new ParsedWindow(null, null, null, null, TimePrecision.UNKNOWN, true);
                }
                Instant start = TemporalIntervals.bucket(reference, TimePrecision.DAY, zone).from();
                Instant end = plus(start, count(relative.group(1)), relative.group(2), zone);
                return new ParsedWindow(start, end, start, end, TimePrecision.DAY, false);
            }

            List<DateMatch> matches = findMatches(fromText, zone);
            if (!matches.isEmpty()) {
                DateMatch start = matches.get(0);
                from = start.start();
                textFrom = from;
                precision = start.precision();
                if (matches.size() > 1 && hasRangeSeparator(fromText)) {
                    DateMatch end = matches.get(1);
                    to = EXCLUSIVE_END.matcher(fromText).find() ? end.start() : end.end();
                    textTo = to;
                    precision = TemporalIntervals.earlierPrecision(precision, end.precision());
                }
            } else if (!isOpenEnd(fromText)) {
                diagnostics.add(ExtractionDiagnostic.of(
                    ExtractionDiagnostic.EXTRACTION_TIME_UNPARSED,
                    "could not parse time expression: " + fromText
                ));
                reported = true;
                unknown = true;
            }
        }

        if (toText != null && !isOpenEnd(toText)) {
            List<DateMatch> matches = findMatches(toText, zone);
            if (matches.isEmpty()) {
                if (!reported) {
                    diagnostics.add(ExtractionDiagnostic.of(
                        ExtractionDiagnostic.EXTRACTION_TIME_UNPARSED,
                        "could not parse time expression: " + toText
                    ));
                    reported = true;
                }
                unknown = true;
            } else {
                DateMatch end = matches.get(0);
                to = EXCLUSIVE_END.matcher(toText).find() ? end.start() : end.end();
                textTo = to;
                precision = precision == TimePrecision.UNKNOWN
                    ? end.precision()
                    : TemporalIntervals.earlierPrecision(precision, end.precision());
            }
        }

        if (from == null && fromText != null && isOpenEnd(fromText)) {
            if (reference == null) {
                if (!reported) {
                    diagnostics.add(ExtractionDiagnostic.of(
                        ExtractionDiagnostic.EXTRACTION_TIME_UNPARSED,
                        "open-ended expression requires referenceTime: " + fromText
                    ));
                }
                unknown = true;
            } else {
                from = TemporalIntervals.bucket(reference, TimePrecision.DAY, zone).from();
                textFrom = from;
                precision = TimePrecision.DAY;
            }
        }

        if (from == null && to == null) {
            unknown = true;
        }

        return new ParsedWindow(from, to, textFrom, textTo, precision, unknown);
    }

    private static boolean hasRangeSeparator(String text) {
        return RANGE_SEPARATOR.matcher(text).find();
    }

    private static boolean isOpenEnd(String text) {
        return OPEN_END.matcher(text).find();
    }

    private static List<DateMatch> findMatches(String text, ZoneId zone) {
        text = stripEndBoundaryQualifier(text);
        if (text.strip().matches("\\d{4}-\\d{2}-\\d{2}T.*")) {
            try {
                Instant instant = java.time.OffsetDateTime.parse(text.strip()).toInstant();
                return List.of(new DateMatch(instant, instant, TimePrecision.SECOND));
            } catch (DateTimeException invalid) {
                return List.of();
            }
        }
        List<DateMatch> matches = new ArrayList<>();
        Matcher iso = ISO_DATE.matcher(text);
        while (iso.find()) {
            DateMatch match = buildIso(iso, zone);
            if (match != null) {
                matches.add(match);
            }
        }
        if (!matches.isEmpty()) {
            return matches;
        }
        Matcher cn = CN_DATE.matcher(text);
        while (cn.find()) {
            DateMatch match = buildCn(cn, zone);
            if (match != null) {
                matches.add(match);
            }
        }
        if (!matches.isEmpty()) {
            return matches;
        }
        Matcher bare = BARE_YEAR.matcher(text);
        while (bare.find()) {
            DateMatch match = build(Integer.parseInt(bare.group(1)), 1, 1, TimePrecision.YEAR, zone);
            if (match != null) {
                matches.add(match);
            }
        }
        return matches;
    }

    /** Removes only a supported trailing end-bound qualifier before parsing the absolute date. */
    public static String stripEndBoundaryQualifier(String text) {
        return EXCLUSIVE_END.matcher(text).replaceFirst("").strip();
    }

    private static DateMatch buildIso(Matcher matcher, ZoneId zone) {
        int year = Integer.parseInt(matcher.group(1));
        String month = matcher.group(2);
        String day = matcher.group(3);
        if (day != null) {
            return build(year, Integer.parseInt(month), Integer.parseInt(day), TimePrecision.DAY, zone);
        }
        if (month != null) {
            return build(year, Integer.parseInt(month), 1, TimePrecision.MONTH, zone);
        }
        return build(year, 1, 1, TimePrecision.YEAR, zone);
    }

    private static DateMatch buildCn(Matcher matcher, ZoneId zone) {
        int year = Integer.parseInt(matcher.group(1));
        String month = matcher.group(2);
        String day = matcher.group(3);
        if (day != null) {
            return build(year, Integer.parseInt(month), Integer.parseInt(day), TimePrecision.DAY, zone);
        }
        if (month != null) {
            return build(year, Integer.parseInt(month), 1, TimePrecision.MONTH, zone);
        }
        return build(year, 1, 1, TimePrecision.YEAR, zone);
    }

    private static DateMatch build(
        int year,
        int month,
        int day,
        TimePrecision precision,
        ZoneId zone
    ) {
        try {
            LocalDate date = LocalDate.of(year, month, day);
            TimeInterval bucket = TemporalIntervals.bucket(
                date.atStartOfDay(zone).toInstant(), precision, zone
            );
            return new DateMatch(bucket.from(), bucket.to(), precision);
        } catch (DateTimeException exception) {
            return null;
        }
    }

    private static Instant plus(Instant start, int count, String unit, ZoneId zone) {
        ZonedDateTime zoned = start.atZone(zone);
        return switch (unit) {
            case "年" -> zoned.plusYears(count).toInstant();
            case "个月", "月" -> zoned.plusMonths(count).toInstant();
            case "天", "日" -> zoned.plusDays(count).toInstant();
            default -> zoned.plusWeeks(count).toInstant();
        };
    }

    private static int count(String token) {
        if (token.chars().allMatch(Character::isDigit)) {
            return Integer.parseInt(token);
        }
        int ten = token.indexOf('十');
        if (ten < 0) {
            return chineseDigit(token.charAt(0));
        }
        int tens = ten == 0 ? 1 : chineseDigit(token.charAt(0));
        int ones = ten == token.length() - 1 ? 0 : chineseDigit(token.charAt(ten + 1));
        return tens * 10 + ones;
    }

    private static int chineseDigit(char value) {
        return switch (value) {
            case '一' -> 1;
            case '二', '两' -> 2;
            case '三' -> 3;
            case '四' -> 4;
            case '五' -> 5;
            case '六' -> 6;
            case '七' -> 7;
            case '八' -> 8;
            case '九' -> 9;
            default -> 0;
        };
    }

    private static ZoneId resolveZone(String zoneText, List<ExtractionDiagnostic> diagnostics) {
        try {
            return ZoneId.of(zoneText);
        } catch (DateTimeException exception) {
            diagnostics.add(ExtractionDiagnostic.of(
                ExtractionDiagnostic.EXTRACTION_TIME_ZONE_INVALID,
                "invalid time zone: " + zoneText
            ));
            return ZoneId.of(DEFAULT_ZONE);
        }
    }

    private record DateMatch(Instant start, Instant end, TimePrecision precision) {
    }

    private record ParsedWindow(
        Instant from,
        Instant to,
        Instant textFrom,
        Instant textTo,
        TimePrecision precision,
        boolean unknown
    ) {
    }
}
