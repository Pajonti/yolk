package eu.pajonti.yolk.shelves;

import eu.pajonti.yolk.jooq.tables.Contributors;
import eu.pajonti.yolk.jooq.tables.CustomFieldDefs;
import eu.pajonti.yolk.jooq.tables.MediaFiles;
import eu.pajonti.yolk.jooq.tables.Series;
import eu.pajonti.yolk.jooq.tables.ShelfItems;
import eu.pajonti.yolk.jooq.tables.Taxonomies;
import eu.pajonti.yolk.jooq.tables.UserWorkProgress;
import eu.pajonti.yolk.jooq.tables.WorkContributors;
import eu.pajonti.yolk.jooq.tables.WorkCustomValues;
import eu.pajonti.yolk.jooq.tables.WorkIdentifiers;
import eu.pajonti.yolk.jooq.tables.WorkSeries;
import eu.pajonti.yolk.jooq.tables.WorkTaxonomies;
import eu.pajonti.yolk.jooq.tables.Works;
import eu.pajonti.yolk.shared.TextNormalizer;
import org.jooq.Condition;
import org.jooq.DSLContext;
import org.jooq.impl.DSL;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Recursive AND/OR Magic Shelf AST compiler (REQ-06-02).
 * Translates structured JSON filter trees strictly into parameterized jOOQ Conditions (zero SQL injection),
 * supporting composite series conditions (series_position=next_unread, series_gaps=any_gap/missing_first),
 * relative dates (within_last, older_than), taxonomies, reading progress and metadata presence.
 */
@Component
public class MagicShelfRuleCompiler {

    private final DSLContext readDsl;
    private final ObjectMapper objectMapper;

    public MagicShelfRuleCompiler(@Qualifier("readDsl") DSLContext readDsl, ObjectMapper objectMapper) {
        this.readDsl = readDsl;
        this.objectMapper = objectMapper;
    }

    public Condition compileJson(String filterJson, String userId) {
        if (filterJson == null || filterJson.isBlank()) {
            return DSL.trueCondition();
        }
        try {
            JsonNode root = objectMapper.readTree(filterJson);
            return compileNode(root, userId, 0);
        } catch (Exception e) {
            throw new IllegalArgumentException("Invalid Magic Shelf filter JSON: " + e.getMessage(), e);
        }
    }

    private Condition compileNode(JsonNode node, String userId, int depth) {
        if (depth > 8) {
            throw new IllegalArgumentException("Magic Shelf rule nesting exceeds maximum depth (8)");
        }
        if (node == null || node.isNull()) return DSL.trueCondition();

        if (node.has("rules") && node.path("rules").isArray()) {
            String op = node.path("op").asText("AND").toUpperCase(Locale.ROOT);
            boolean isOr = "OR".equals(op);
            List<Condition> parts = new ArrayList<>();
            for (JsonNode child : node.path("rules")) {
                parts.add(compileNode(child, userId, depth + 1));
            }
            if (parts.isEmpty()) return DSL.trueCondition();
            return isOr ? DSL.or(parts) : DSL.and(parts);
        }

        String field = node.path("field").asText("").toLowerCase(Locale.ROOT);
        String operator = node.path("operator").asText("eq").toLowerCase(Locale.ROOT);
        JsonNode value = node.get("value");
        return compileLeaf(field, operator, value, userId);
    }

    private Condition compileLeaf(String field, String op, JsonNode val, String userId) {
        return switch (field) {
            case "library_id" -> stringField(Works.WORKS.LIBRARY_ID, op, val);
            case "media_mode" -> stringField(Works.WORKS.MEDIA_MODE, op, val);
            case "title" -> textField(Works.WORKS.TITLE, op, val);
            case "publisher" -> textField(Works.WORKS.PUBLISHER, op, val);
            case "language" -> stringField(Works.WORKS.LANGUAGE, op, val);
            case "is_physical" -> Works.WORKS.IS_PHYSICAL.eq(boolVal(val) ? 1 : 0);
            case "explicit" -> Works.WORKS.EXPLICIT.eq(boolVal(val) ? 1 : 0);
            case "published_year" -> intField(Works.WORKS.PUBLISHED_YEAR, op, val);
            case "page_count" -> intField(Works.WORKS.PAGE_COUNT, op, val);
            case "age_rating" -> intField(Works.WORKS.AGE_RATING, op, val);
            case "added_at" -> dateField(Works.WORKS.ADDED_AT, op, val);
            case "shelf_id" -> {
                List<String> ids = stringList(val);
                Condition ex = DSL.exists(DSL.selectOne().from(ShelfItems.SHELF_ITEMS)
                        .where(ShelfItems.SHELF_ITEMS.WORK_ID.eq(Works.WORKS.ID)
                                .and(ShelfItems.SHELF_ITEMS.SHELF_ID.in(ids))));
                yield "not_in".equals(op) || "neq".equals(op) ? DSL.not(ex) : ex;
            }
            case "author" -> {
                String norm = TextNormalizer.foldForSearch(textVal(val));
                Condition ex = DSL.exists(DSL.selectOne().from(WorkContributors.WORK_CONTRIBUTORS)
                        .join(Contributors.CONTRIBUTORS).on(Contributors.CONTRIBUTORS.ID.eq(WorkContributors.WORK_CONTRIBUTORS.CONTRIBUTOR_ID))
                        .where(WorkContributors.WORK_CONTRIBUTORS.WORK_ID.eq(Works.WORKS.ID)
                                .and(Contributors.CONTRIBUTORS.NORMALIZED_NAME.like("%" + norm + "%"))));
                yield "neq".equals(op) || "not_contains".equals(op) ? DSL.not(ex) : ex;
            }
            case "series" -> {
                String norm = TextNormalizer.foldForSearch(textVal(val));
                Condition ex = DSL.exists(DSL.selectOne().from(WorkSeries.WORK_SERIES)
                        .join(Series.SERIES).on(Series.SERIES.ID.eq(WorkSeries.WORK_SERIES.SERIES_ID))
                        .where(WorkSeries.WORK_SERIES.WORK_ID.eq(Works.WORKS.ID)
                                .and(Series.SERIES.NORMALIZED_TITLE.like("%" + norm + "%"))));
                yield "neq".equals(op) || "not_contains".equals(op) ? DSL.not(ex) : ex;
            }
            case "category" -> taxonomyCond("CATEGORY", op, val);
            case "tag" -> taxonomyCond("TAG", op, val);
            case "mood" -> taxonomyCond("MOOD", op, val);
            case "format" -> {
                List<String> fmts = stringList(val).stream().map(s -> s.toUpperCase(Locale.ROOT)).toList();
                Condition ex = DSL.exists(DSL.selectOne().from(MediaFiles.MEDIA_FILES)
                        .where(MediaFiles.MEDIA_FILES.WORK_ID.eq(Works.WORKS.ID)
                                .and(MediaFiles.MEDIA_FILES.FILE_TYPE.in(fmts))
                                .and(MediaFiles.MEDIA_FILES.IS_MISSING.eq(0))));
                yield "not_in".equals(op) || "neq".equals(op) ? DSL.not(ex) : ex;
            }
            case "read_status" -> readStatusCond(op, val, userId);
            case "personal_rating" -> progressDoubleCond(UserWorkProgress.USER_WORK_PROGRESS.PERSONAL_RATING, op, val, userId);
            case "progress_percent" -> progressDoubleCond(UserWorkProgress.USER_WORK_PROGRESS.PROGRESS_PERCENT, op, val, userId);
            case "series_position" -> seriesPositionCond(textVal(val), userId);
            case "series_gaps" -> seriesGapsCond(textVal(val));
            case "metadata_presence" -> metadataPresenceCond(op, textVal(val));
            default -> field.startsWith("custom.") ? customFieldCond(field.substring("custom.".length()), op, val) : DSL.trueCondition();
        };
    }

    private Condition customFieldCond(String slug, String op, JsonNode val) {
        if (slug == null || slug.isBlank()) return DSL.trueCondition();
        var def = readDsl.selectFrom(CustomFieldDefs.CUSTOM_FIELD_DEFS)
                .where(CustomFieldDefs.CUSTOM_FIELD_DEFS.SLUG.eq(slug.trim().toLowerCase(Locale.ROOT)))
                .fetchOne();
        if (def == null) {
            return "is_empty".equals(op) || "missing".equals(op) ? DSL.trueCondition() : DSL.falseCondition();
        }
        String fieldId = def.getId();
        if ("is_empty".equals(op) || "missing".equals(op)) {
            return DSL.notExists(DSL.selectOne().from(WorkCustomValues.WORK_CUSTOM_VALUES)
                    .where(WorkCustomValues.WORK_CUSTOM_VALUES.WORK_ID.eq(Works.WORKS.ID)
                            .and(WorkCustomValues.WORK_CUSTOM_VALUES.FIELD_ID.eq(fieldId))));
        }
        if ("is_not_empty".equals(op) || "present".equals(op)) {
            return DSL.exists(DSL.selectOne().from(WorkCustomValues.WORK_CUSTOM_VALUES)
                    .where(WorkCustomValues.WORK_CUSTOM_VALUES.WORK_ID.eq(Works.WORKS.ID)
                            .and(WorkCustomValues.WORK_CUSTOM_VALUES.FIELD_ID.eq(fieldId))));
        }

        String ft = def.getFieldType();
        Condition valueCond;
        if ("BOOL".equals(ft)) {
            int expected = boolVal(val) ? 1 : 0;
            valueCond = "neq".equals(op)
                    ? WorkCustomValues.WORK_CUSTOM_VALUES.VALUE_BOOL.ne(expected)
                    : WorkCustomValues.WORK_CUSTOM_VALUES.VALUE_BOOL.eq(expected);
        } else if ("INT".equals(ft) || "FLOAT".equals(ft) || "RATING".equals(ft)) {
            double num = val != null ? val.asDouble(0.0) : 0.0;
            valueCond = switch (op) {
                case "gt" -> WorkCustomValues.WORK_CUSTOM_VALUES.VALUE_NUM.gt(num);
                case "gte" -> WorkCustomValues.WORK_CUSTOM_VALUES.VALUE_NUM.ge(num);
                case "lt" -> WorkCustomValues.WORK_CUSTOM_VALUES.VALUE_NUM.lt(num);
                case "lte" -> WorkCustomValues.WORK_CUSTOM_VALUES.VALUE_NUM.le(num);
                case "neq" -> WorkCustomValues.WORK_CUSTOM_VALUES.VALUE_NUM.ne(num);
                default -> WorkCustomValues.WORK_CUSTOM_VALUES.VALUE_NUM.eq(num);
            };
        } else {
            List<String> lowerList = stringList(val).stream().map(s -> s.toLowerCase(Locale.ROOT)).toList();
            String s = textVal(val).toLowerCase(Locale.ROOT);
            valueCond = switch (op) {
                case "contains" -> DSL.lower(WorkCustomValues.WORK_CUSTOM_VALUES.VALUE_TEXT).like("%" + s + "%");
                case "in" -> DSL.lower(WorkCustomValues.WORK_CUSTOM_VALUES.VALUE_TEXT).in(lowerList);
                case "gt" -> WorkCustomValues.WORK_CUSTOM_VALUES.VALUE_TEXT.gt(textVal(val));
                case "gte" -> WorkCustomValues.WORK_CUSTOM_VALUES.VALUE_TEXT.ge(textVal(val));
                case "lt" -> WorkCustomValues.WORK_CUSTOM_VALUES.VALUE_TEXT.lt(textVal(val));
                case "lte" -> WorkCustomValues.WORK_CUSTOM_VALUES.VALUE_TEXT.le(textVal(val));
                default -> DSL.lower(WorkCustomValues.WORK_CUSTOM_VALUES.VALUE_TEXT).eq(s);
            };
        }

        Condition ex = DSL.exists(DSL.selectOne().from(WorkCustomValues.WORK_CUSTOM_VALUES)
                .where(WorkCustomValues.WORK_CUSTOM_VALUES.WORK_ID.eq(Works.WORKS.ID)
                        .and(WorkCustomValues.WORK_CUSTOM_VALUES.FIELD_ID.eq(fieldId))
                        .and(valueCond)));
        if ("neq".equals(op) || "not_contains".equals(op) || "not_in".equals(op)) {
            if ("not_contains".equals(op)) {
                String s = textVal(val).toLowerCase(Locale.ROOT);
                return DSL.notExists(DSL.selectOne().from(WorkCustomValues.WORK_CUSTOM_VALUES)
                        .where(WorkCustomValues.WORK_CUSTOM_VALUES.WORK_ID.eq(Works.WORKS.ID)
                                .and(WorkCustomValues.WORK_CUSTOM_VALUES.FIELD_ID.eq(fieldId))
                                .and(DSL.lower(WorkCustomValues.WORK_CUSTOM_VALUES.VALUE_TEXT).like("%" + s + "%"))));
            }
            if ("not_in".equals(op)) {
                List<String> lowerList = stringList(val).stream().map(x -> x.toLowerCase(Locale.ROOT)).toList();
                return DSL.notExists(DSL.selectOne().from(WorkCustomValues.WORK_CUSTOM_VALUES)
                        .where(WorkCustomValues.WORK_CUSTOM_VALUES.WORK_ID.eq(Works.WORKS.ID)
                                .and(WorkCustomValues.WORK_CUSTOM_VALUES.FIELD_ID.eq(fieldId))
                                .and(DSL.lower(WorkCustomValues.WORK_CUSTOM_VALUES.VALUE_TEXT).in(lowerList))));
            }
        }
        return ex;
    }

    private Condition readStatusCond(String op, JsonNode val, String userId) {
        List<String> statuses = stringList(val).stream().map(s -> s.toUpperCase(Locale.ROOT)).toList();
        boolean includesUnset = statuses.contains("UNSET");
        Condition inProgress = DSL.exists(DSL.selectOne().from(UserWorkProgress.USER_WORK_PROGRESS)
                .where(UserWorkProgress.USER_WORK_PROGRESS.WORK_ID.eq(Works.WORKS.ID)
                        .and(UserWorkProgress.USER_WORK_PROGRESS.USER_ID.eq(userId))
                        .and(UserWorkProgress.USER_WORK_PROGRESS.READ_STATUS.in(statuses))));
        Condition noRow = DSL.notExists(DSL.selectOne().from(UserWorkProgress.USER_WORK_PROGRESS)
                .where(UserWorkProgress.USER_WORK_PROGRESS.WORK_ID.eq(Works.WORKS.ID)
                        .and(UserWorkProgress.USER_WORK_PROGRESS.USER_ID.eq(userId))));
        Condition match = includesUnset ? inProgress.or(noRow) : inProgress;
        return ("neq".equals(op) || "not_in".equals(op)) ? DSL.not(match) : match;
    }

    private Condition progressDoubleCond(org.jooq.Field<Double> field, String op, JsonNode val, String userId) {
        double v = val != null ? val.asDouble(0.0) : 0.0;
        Condition cmp = switch (op) {
            case "gt" -> field.gt(v);
            case "gte" -> field.ge(v);
            case "lt" -> field.lt(v);
            case "lte" -> field.le(v);
            default -> field.eq(v);
        };
        return DSL.exists(DSL.selectOne().from(UserWorkProgress.USER_WORK_PROGRESS)
                .where(UserWorkProgress.USER_WORK_PROGRESS.WORK_ID.eq(Works.WORKS.ID)
                        .and(UserWorkProgress.USER_WORK_PROGRESS.USER_ID.eq(userId))
                        .and(cmp)));
    }

    /**
     * Evaluates composite series_position rules: next_unread | first | last.
     */
    private Condition seriesPositionCond(String mode, String userId) {
        var rows = readDsl.select(
                        WorkSeries.WORK_SERIES.SERIES_ID,
                        WorkSeries.WORK_SERIES.WORK_ID,
                        WorkSeries.WORK_SERIES.POSITION_NUM,
                        DSL.coalesce(UserWorkProgress.USER_WORK_PROGRESS.READ_STATUS, "UNSET"))
                .from(WorkSeries.WORK_SERIES)
                .join(Works.WORKS).on(Works.WORKS.ID.eq(WorkSeries.WORK_SERIES.WORK_ID).and(Works.WORKS.DELETED_AT.isNull()))
                .leftJoin(UserWorkProgress.USER_WORK_PROGRESS)
                .on(UserWorkProgress.USER_WORK_PROGRESS.WORK_ID.eq(WorkSeries.WORK_SERIES.WORK_ID)
                        .and(UserWorkProgress.USER_WORK_PROGRESS.USER_ID.eq(userId)))
                .orderBy(WorkSeries.WORK_SERIES.SERIES_ID.asc(), WorkSeries.WORK_SERIES.POSITION_NUM.asc().nullsLast())
                .fetch();

        Map<String, List<org.jooq.Record4<String, String, Double, String>>> bySeries = new HashMap<>();
        for (var r : rows) {
            bySeries.computeIfAbsent(r.value1(), k -> new ArrayList<>()).add(r);
        }

        Set<String> matchedWorkIds = new LinkedHashSet<>();
        for (var list : bySeries.values()) {
            if (list.isEmpty()) continue;
            if ("first".equalsIgnoreCase(mode)) {
                matchedWorkIds.add(list.getFirst().value2());
            } else if ("last".equalsIgnoreCase(mode)) {
                matchedWorkIds.add(list.getLast().value2());
            } else if ("next_unread".equalsIgnoreCase(mode)) {
                boolean hasStarted = list.stream().anyMatch(r -> "READ".equals(r.value4()) || "READING".equals(r.value4()));
                if (!hasStarted) continue;
                list.stream()
                        .filter(r -> !"READ".equals(r.value4()))
                        .findFirst()
                        .ifPresent(r -> matchedWorkIds.add(r.value2()));
            }
        }
        return matchedWorkIds.isEmpty() ? DSL.falseCondition() : Works.WORKS.ID.in(matchedWorkIds);
    }

    /**
     * Evaluates series_gaps rules: any_gap | missing_first (detects missing integer book numbers in owned series).
     */
    private Condition seriesGapsCond(String mode) {
        var rows = readDsl.select(WorkSeries.WORK_SERIES.SERIES_ID, WorkSeries.WORK_SERIES.WORK_ID, WorkSeries.WORK_SERIES.POSITION_NUM)
                .from(WorkSeries.WORK_SERIES)
                .join(Works.WORKS).on(Works.WORKS.ID.eq(WorkSeries.WORK_SERIES.WORK_ID).and(Works.WORKS.DELETED_AT.isNull()))
                .where(WorkSeries.WORK_SERIES.POSITION_NUM.isNotNull())
                .fetch();

        Map<String, List<org.jooq.Record3<String, String, Double>>> bySeries = new HashMap<>();
        for (var r : rows) {
            bySeries.computeIfAbsent(r.value1(), k -> new ArrayList<>()).add(r);
        }

        Set<String> matchedWorkIds = new LinkedHashSet<>();
        for (var list : bySeries.values()) {
            List<Integer> ints = list.stream()
                    .map(r -> r.value3().intValue())
                    .filter(n -> n >= 1)
                    .distinct()
                    .sorted()
                    .toList();
            if (ints.isEmpty()) continue;
            boolean missingFirst = ints.getFirst() > 1;
            boolean anyGap = missingFirst;
            for (int i = 1; i < ints.size(); i++) {
                if (ints.get(i) - ints.get(i - 1) > 1) {
                    anyGap = true;
                    break;
                }
            }
            if (("missing_first".equalsIgnoreCase(mode) && missingFirst)
                    || (!"missing_first".equalsIgnoreCase(mode) && anyGap)) {
                for (var r : list) matchedWorkIds.add(r.value2());
            }
        }
        return matchedWorkIds.isEmpty() ? DSL.falseCondition() : Works.WORKS.ID.in(matchedWorkIds);
    }

    private Condition metadataPresenceCond(String op, String target) {
        Condition present = switch (target.toLowerCase(Locale.ROOT)) {
            case "cover" -> Works.WORKS.BOOK_COVER_PATH.isNotNull().or(Works.WORKS.AUDIO_COVER_PATH.isNotNull());
            case "description" -> Works.WORKS.DESCRIPTION.isNotNull().and(Works.WORKS.DESCRIPTION.ne(""));
            case "series" -> DSL.exists(DSL.selectOne().from(WorkSeries.WORK_SERIES).where(WorkSeries.WORK_SERIES.WORK_ID.eq(Works.WORKS.ID)));
            case "isbn" -> DSL.exists(DSL.selectOne().from(WorkIdentifiers.WORK_IDENTIFIERS)
                    .where(WorkIdentifiers.WORK_IDENTIFIERS.WORK_ID.eq(Works.WORKS.ID)
                            .and(WorkIdentifiers.WORK_IDENTIFIERS.PROVIDER_TYPE.in("isbn13", "isbn10"))));
            default -> DSL.trueCondition();
        };
        return ("missing".equals(op) || "is_empty".equals(op) || "neq".equals(op)) ? DSL.not(present) : present;
    }

    private Condition taxonomyCond(String kind, String op, JsonNode val) {
        List<String> norms = stringList(val).stream().map(TextNormalizer::foldForSearch).filter(s -> !s.isEmpty()).toList();
        if (norms.isEmpty()) return DSL.trueCondition();
        Condition ex = DSL.exists(DSL.selectOne().from(WorkTaxonomies.WORK_TAXONOMIES)
                .join(Taxonomies.TAXONOMIES).on(Taxonomies.TAXONOMIES.ID.eq(WorkTaxonomies.WORK_TAXONOMIES.TAXONOMY_ID))
                .where(WorkTaxonomies.WORK_TAXONOMIES.WORK_ID.eq(Works.WORKS.ID)
                        .and(Taxonomies.TAXONOMIES.KIND.eq(kind))
                        .and(Taxonomies.TAXONOMIES.NORMALIZED_NAME.in(norms))));
        return ("neq".equals(op) || "not_in".equals(op)) ? DSL.not(ex) : ex;
    }

    private Condition stringField(org.jooq.Field<String> field, String op, JsonNode val) {
        List<String> vals = stringList(val);
        return switch (op) {
            case "in" -> field.in(vals);
            case "not_in" -> field.notIn(vals);
            case "neq" -> field.ne(textVal(val));
            default -> field.eq(textVal(val));
        };
    }

    private Condition textField(org.jooq.Field<String> field, String op, JsonNode val) {
        String s = textVal(val).toLowerCase(Locale.ROOT);
        return switch (op) {
            case "contains" -> DSL.lower(field).like("%" + s + "%");
            case "not_contains" -> DSL.lower(field).notLike("%" + s + "%");
            case "neq" -> DSL.lower(field).ne(s);
            default -> DSL.lower(field).eq(s);
        };
    }

    private Condition intField(org.jooq.Field<Integer> field, String op, JsonNode val) {
        int v = val != null ? val.asInt(0) : 0;
        return switch (op) {
            case "gt" -> field.gt(v);
            case "gte" -> field.ge(v);
            case "lt" -> field.lt(v);
            case "lte" -> field.le(v);
            case "neq" -> field.ne(v);
            default -> field.eq(v);
        };
    }

    private Condition dateField(org.jooq.Field<String> field, String op, JsonNode val) {
        if ("within_last".equals(op)) {
            int days = val != null ? Math.max(1, val.asInt(30)) : 30;
            String cutoff = Instant.now().minus(days, ChronoUnit.DAYS).toString();
            return field.ge(cutoff);
        }
        if ("older_than".equals(op)) {
            int days = val != null ? Math.max(1, val.asInt(30)) : 30;
            String cutoff = Instant.now().minus(days, ChronoUnit.DAYS).toString();
            return field.lt(cutoff);
        }
        String iso = textVal(val);
        return "lt".equals(op) ? field.lt(iso) : field.ge(iso);
    }

    private String textVal(JsonNode v) {
        return v == null || v.isNull() ? "" : v.asText("").trim();
    }

    private boolean boolVal(JsonNode v) {
        return v != null && (v.asBoolean(false) || "true".equalsIgnoreCase(v.asText()));
    }

    private List<String> stringList(JsonNode v) {
        if (v == null || v.isNull()) return List.of();
        if (v.isArray()) {
            List<String> out = new ArrayList<>();
            for (JsonNode n : v) out.add(n.asText("").trim());
            return out.stream().filter(s -> !s.isEmpty()).toList();
        }
        String s = v.asText("").trim();
        return s.isEmpty() ? List.of() : List.of(s);
    }
}
