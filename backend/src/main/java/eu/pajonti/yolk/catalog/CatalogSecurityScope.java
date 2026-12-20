package eu.pajonti.yolk.catalog;

import eu.pajonti.yolk.jooq.tables.CustomFieldDefs;
import eu.pajonti.yolk.jooq.tables.Taxonomies;
import eu.pajonti.yolk.jooq.tables.WorkCustomValues;
import eu.pajonti.yolk.jooq.tables.WorkTaxonomies;
import eu.pajonti.yolk.jooq.tables.Works;
import eu.pajonti.yolk.security.ContentRestrictionService;
import eu.pajonti.yolk.security.YolkPrincipal;
import eu.pajonti.yolk.shared.TextNormalizer;
import org.jooq.Condition;
import org.jooq.impl.DSL;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * Transverse catalog visibility scope enforcing per-user library assignments and
 * content restrictions (ALLOW_ONLY / EXCLUDE on library, category, tag, mood, explicit, age_rating)
 * across Web, Search, Shelves, Magic Shelves, Dashboard and Web Readers (REQ-13-02).
 */
@Component
public class CatalogSecurityScope {

    private final LibraryService libraryService;
    private final ContentRestrictionService restrictionService;

    public CatalogSecurityScope(LibraryService libraryService, ContentRestrictionService restrictionService) {
        this.libraryService = libraryService;
        this.restrictionService = restrictionService;
    }

    public Condition visibleWorksCondition(YolkPrincipal principal) {
        Condition cond = Works.WORKS.DELETED_AT.isNull();
        if (principal == null) {
            return DSL.falseCondition();
        }
        if (principal.isAdmin()) {
            return cond;
        }

        // 1. Accessible libraries
        Set<String> accessibleLibs = libraryService.resolveAccessibleLibraryIds(principal);
        if (accessibleLibs.isEmpty()) {
            return DSL.falseCondition();
        }
        cond = cond.and(Works.WORKS.LIBRARY_ID.in(accessibleLibs));

        // 2. Content restrictions
        List<ContentRestrictionService.RestrictionRule> rules = restrictionService.listForUser(principal.userId());
        if (rules.isEmpty()) {
            return cond;
        }

        List<String> allowLibraries = new ArrayList<>();
        List<String> excludeLibraries = new ArrayList<>();
        List<String> allowCategories = new ArrayList<>();
        List<String> excludeCategories = new ArrayList<>();
        List<String> allowTags = new ArrayList<>();
        List<String> excludeTags = new ArrayList<>();
        List<String> allowMoods = new ArrayList<>();
        List<String> excludeMoods = new ArrayList<>();
        List<String> allowCustom = new ArrayList<>();
        List<String> excludeCustom = new ArrayList<>();
        boolean blockExplicit = false;
        Integer maxAgeRating = null;

        for (var r : rules) {
            String val = r.targetValue() == null ? "" : r.targetValue().trim();
            if (val.isEmpty()) continue;
            boolean allowOnly = r.mode() == ContentRestrictionService.RestrictionMode.ALLOW_ONLY;
            switch (r.type()) {
                case LIBRARY -> (allowOnly ? allowLibraries : excludeLibraries).add(val);
                case CATEGORY -> (allowOnly ? allowCategories : excludeCategories).add(TextNormalizer.foldForSearch(val));
                case TAG -> (allowOnly ? allowTags : excludeTags).add(TextNormalizer.foldForSearch(val));
                case MOOD -> (allowOnly ? allowMoods : excludeMoods).add(TextNormalizer.foldForSearch(val));
                case EXPLICIT -> {
                    if (!allowOnly || "false".equalsIgnoreCase(val)) {
                        blockExplicit = true;
                    }
                }
                case AGE_RATING -> {
                    try {
                        int cap = Integer.parseInt(val);
                        maxAgeRating = (maxAgeRating == null) ? cap : Math.min(maxAgeRating, cap);
                    } catch (NumberFormatException ignored) {
                        // ignore non-numeric
                    }
                }
                case CUSTOM_FIELD -> (allowOnly ? allowCustom : excludeCustom).add(val);
            }
        }

        if (!allowLibraries.isEmpty()) {
            cond = cond.and(Works.WORKS.LIBRARY_ID.in(allowLibraries));
        }
        if (!excludeLibraries.isEmpty()) {
            cond = cond.and(Works.WORKS.LIBRARY_ID.notIn(excludeLibraries));
        }
        if (blockExplicit) {
            cond = cond.and(Works.WORKS.EXPLICIT.eq(0));
        }
        if (maxAgeRating != null) {
            cond = cond.and(Works.WORKS.AGE_RATING.isNull().or(Works.WORKS.AGE_RATING.le(maxAgeRating)));
        }

        cond = applyTaxonomyRestriction(cond, "CATEGORY", allowCategories, excludeCategories);
        cond = applyTaxonomyRestriction(cond, "TAG", allowTags, excludeTags);
        cond = applyTaxonomyRestriction(cond, "MOOD", allowMoods, excludeMoods);
        cond = applyCustomFieldRestrictions(cond, allowCustom, excludeCustom);
        return cond;
    }

    private Condition applyCustomFieldRestrictions(Condition base, List<String> allow, List<String> exclude) {
        Condition c = base;
        if (!allow.isEmpty()) {
            List<Condition> allowMatches = new ArrayList<>();
            for (String expr : allow) {
                allowMatches.add(customFieldMatchCondition(expr));
            }
            c = c.and(DSL.or(allowMatches));
        }
        for (String expr : exclude) {
            c = c.and(DSL.not(customFieldMatchCondition(expr)));
        }
        return c;
    }

    private Condition customFieldMatchCondition(String expr) {
        int eq = expr.indexOf('=');
        String slug = (eq > 0 ? expr.substring(0, eq) : expr).trim().toLowerCase();
        String expected = eq > 0 ? expr.substring(eq + 1).trim().toLowerCase() : null;
        Condition inner = WorkCustomValues.WORK_CUSTOM_VALUES.WORK_ID.eq(Works.WORKS.ID)
                .and(CustomFieldDefs.CUSTOM_FIELD_DEFS.SLUG.eq(slug));
        if (expected != null && !expected.isEmpty()) {
            if ("true".equals(expected) || "false".equals(expected)) {
                int b = "true".equals(expected) ? 1 : 0;
                inner = inner.and(WorkCustomValues.WORK_CUSTOM_VALUES.VALUE_BOOL.eq(b)
                        .or(DSL.lower(WorkCustomValues.WORK_CUSTOM_VALUES.VALUE_TEXT).eq(expected)));
            } else {
                inner = inner.and(DSL.lower(WorkCustomValues.WORK_CUSTOM_VALUES.VALUE_TEXT).eq(expected)
                        .or(DSL.lower(WorkCustomValues.WORK_CUSTOM_VALUES.VALUE_TEXT).like("%" + expected + "%")));
            }
        } else {
            inner = inner.and(WorkCustomValues.WORK_CUSTOM_VALUES.VALUE_BOOL.eq(1)
                    .or(WorkCustomValues.WORK_CUSTOM_VALUES.VALUE_TEXT.isNotNull().and(WorkCustomValues.WORK_CUSTOM_VALUES.VALUE_TEXT.ne(""))));
        }
        return DSL.exists(
                DSL.selectOne()
                        .from(WorkCustomValues.WORK_CUSTOM_VALUES)
                        .join(CustomFieldDefs.CUSTOM_FIELD_DEFS)
                        .on(CustomFieldDefs.CUSTOM_FIELD_DEFS.ID.eq(WorkCustomValues.WORK_CUSTOM_VALUES.FIELD_ID))
                        .where(inner)
        );
    }

    private Condition applyTaxonomyRestriction(Condition base, String kind, List<String> allow, List<String> exclude) {
        Condition c = base;
        if (!allow.isEmpty()) {
            c = c.and(DSL.exists(
                    DSL.selectOne()
                            .from(WorkTaxonomies.WORK_TAXONOMIES)
                            .join(Taxonomies.TAXONOMIES).on(Taxonomies.TAXONOMIES.ID.eq(WorkTaxonomies.WORK_TAXONOMIES.TAXONOMY_ID))
                            .where(WorkTaxonomies.WORK_TAXONOMIES.WORK_ID.eq(Works.WORKS.ID)
                                    .and(Taxonomies.TAXONOMIES.KIND.eq(kind))
                                    .and(Taxonomies.TAXONOMIES.NORMALIZED_NAME.in(allow)))
            ));
        }
        if (!exclude.isEmpty()) {
            c = c.and(DSL.notExists(
                    DSL.selectOne()
                            .from(WorkTaxonomies.WORK_TAXONOMIES)
                            .join(Taxonomies.TAXONOMIES).on(Taxonomies.TAXONOMIES.ID.eq(WorkTaxonomies.WORK_TAXONOMIES.TAXONOMY_ID))
                            .where(WorkTaxonomies.WORK_TAXONOMIES.WORK_ID.eq(Works.WORKS.ID)
                                    .and(Taxonomies.TAXONOMIES.KIND.eq(kind))
                                    .and(Taxonomies.TAXONOMIES.NORMALIZED_NAME.in(exclude)))
            ));
        }
        return c;
    }
}
