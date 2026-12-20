package eu.pajonti.yolk.catalog.customfields;

import eu.pajonti.yolk.catalog.CatalogService;
import eu.pajonti.yolk.jooq.tables.CustomFieldDefs;
import eu.pajonti.yolk.jooq.tables.WorkCustomValues;
import eu.pajonti.yolk.jooq.tables.Works;
import eu.pajonti.yolk.jooq.tables.records.CustomFieldDefsRecord;
import eu.pajonti.yolk.jooq.tables.records.WorkCustomValuesRecord;
import eu.pajonti.yolk.security.Permission;
import eu.pajonti.yolk.security.YolkPrincipal;
import eu.pajonti.yolk.users.AuditAction;
import eu.pajonti.yolk.users.AuditService;
import org.jooq.DSLContext;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Typed Custom Fields Engine (REQ-05-03):
 * Supports TEXT, INT, FLOAT, BOOL, RATING, ENUM, DATE and MULTI_TEXT definitions and per-work values,
 * integrated with Magic Shelves (custom.<slug>) and Content Restrictions (CUSTOM_FIELD).
 */
@Service
public class CustomFieldService {

    public static final Set<String> VALID_TYPES = Set.of(
            "TEXT", "INT", "FLOAT", "BOOL", "RATING", "ENUM", "DATE", "MULTI_TEXT"
    );

    public record CustomFieldDefView(
            String id,
            String slug,
            String label,
            String fieldType,
            String description,
            List<String> enumOptions,
            String defaultValue,
            boolean showOnCard,
            int displayOrder,
            String createdAt
    ) {}

    public record UpsertFieldDefRequest(
            String slug,
            String label,
            String fieldType,
            String description,
            List<String> enumOptions,
            String defaultValue,
            Boolean showOnCard,
            Integer displayOrder
    ) {}

    public record WorkCustomValueView(
            String fieldId,
            String slug,
            String label,
            String fieldType,
            List<String> enumOptions,
            String valueText,
            Double valueNum,
            Boolean valueBool,
            List<String> valueList
    ) {}

    public record SetWorkCustomValueInput(
            String fieldId,
            String slug,
            String valueText,
            Double valueNum,
            Boolean valueBool,
            List<String> valueList
    ) {}

    private final DSLContext writeDsl;
    private final DSLContext readDsl;
    private final CatalogService catalogService;
    private final AuditService audit;
    private final ObjectMapper objectMapper;

    public CustomFieldService(
            @Qualifier("writeDsl") DSLContext writeDsl,
            @Qualifier("readDsl") DSLContext readDsl,
            CatalogService catalogService,
            AuditService audit,
            ObjectMapper objectMapper
    ) {
        this.writeDsl = writeDsl;
        this.readDsl = readDsl;
        this.catalogService = catalogService;
        this.audit = audit;
        this.objectMapper = objectMapper;
    }

    public List<CustomFieldDefView> listDefs() {
        return readDsl.selectFrom(CustomFieldDefs.CUSTOM_FIELD_DEFS)
                .orderBy(CustomFieldDefs.CUSTOM_FIELD_DEFS.DISPLAY_ORDER.asc(), CustomFieldDefs.CUSTOM_FIELD_DEFS.LABEL.asc())
                .fetch(this::toDefView);
    }

    @Transactional
    public CustomFieldDefView createDef(YolkPrincipal principal, UpsertFieldDefRequest req, String ip, String ua) {
        requireAdminOrMetadataConfig(principal);
        if (req == null || req.label() == null || req.label().isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "label is required");
        }
        String fieldType = req.fieldType() == null ? "TEXT" : req.fieldType().trim().toUpperCase(Locale.ROOT);
        if (!VALID_TYPES.contains(fieldType)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid custom field type: " + fieldType);
        }
        String slug = normalizeSlug(req.slug() != null && !req.slug().isBlank() ? req.slug() : req.label());
        if (writeDsl.fetchExists(CustomFieldDefs.CUSTOM_FIELD_DEFS, CustomFieldDefs.CUSTOM_FIELD_DEFS.SLUG.eq(slug))) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Custom field slug already exists: " + slug);
        }

        List<String> options = req.enumOptions() == null ? List.of() : req.enumOptions().stream()
                .map(String::trim).filter(s -> !s.isEmpty()).distinct().toList();
        if ("ENUM".equals(fieldType) && options.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "ENUM custom field requires non-empty enumOptions");
        }

        String id = UUID.randomUUID().toString();
        String now = Instant.now().toString();
        writeDsl.insertInto(CustomFieldDefs.CUSTOM_FIELD_DEFS)
                .set(CustomFieldDefs.CUSTOM_FIELD_DEFS.ID, id)
                .set(CustomFieldDefs.CUSTOM_FIELD_DEFS.SLUG, slug)
                .set(CustomFieldDefs.CUSTOM_FIELD_DEFS.LABEL, req.label().trim())
                .set(CustomFieldDefs.CUSTOM_FIELD_DEFS.FIELD_TYPE, fieldType)
                .set(CustomFieldDefs.CUSTOM_FIELD_DEFS.DESCRIPTION, req.description())
                .set(CustomFieldDefs.CUSTOM_FIELD_DEFS.ENUM_OPTIONS_JSON, writeJson(options))
                .set(CustomFieldDefs.CUSTOM_FIELD_DEFS.DEFAULT_VALUE, req.defaultValue())
                .set(CustomFieldDefs.CUSTOM_FIELD_DEFS.SHOW_ON_CARD, Boolean.TRUE.equals(req.showOnCard()) ? 1 : 0)
                .set(CustomFieldDefs.CUSTOM_FIELD_DEFS.DISPLAY_ORDER, req.displayOrder() == null ? 0 : req.displayOrder())
                .set(CustomFieldDefs.CUSTOM_FIELD_DEFS.CREATED_AT, now)
                .set(CustomFieldDefs.CUSTOM_FIELD_DEFS.UPDATED_AT, now)
                .execute();

        audit.record(AuditAction.CUSTOM_FIELD_UPDATED, "INFO", principal, "CUSTOM_FIELD_DEF", id, ip, ua, Map.of(
                "action", "CREATE", "slug", slug, "fieldType", fieldType
        ));
        return toDefView(writeDsl.selectFrom(CustomFieldDefs.CUSTOM_FIELD_DEFS).where(CustomFieldDefs.CUSTOM_FIELD_DEFS.ID.eq(id)).fetchOne());
    }

    @Transactional
    public CustomFieldDefView updateDef(YolkPrincipal principal, String id, UpsertFieldDefRequest req, String ip, String ua) {
        requireAdminOrMetadataConfig(principal);
        CustomFieldDefsRecord existing = writeDsl.selectFrom(CustomFieldDefs.CUSTOM_FIELD_DEFS)
                .where(CustomFieldDefs.CUSTOM_FIELD_DEFS.ID.eq(id)).fetchOne();
        if (existing == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Custom field definition not found");
        }
        String now = Instant.now().toString();
        var upd = writeDsl.update(CustomFieldDefs.CUSTOM_FIELD_DEFS).set(CustomFieldDefs.CUSTOM_FIELD_DEFS.UPDATED_AT, now);
        if (req.label() != null && !req.label().isBlank()) upd = upd.set(CustomFieldDefs.CUSTOM_FIELD_DEFS.LABEL, req.label().trim());
        if (req.description() != null) upd = upd.set(CustomFieldDefs.CUSTOM_FIELD_DEFS.DESCRIPTION, req.description());
        if (req.enumOptions() != null) upd = upd.set(CustomFieldDefs.CUSTOM_FIELD_DEFS.ENUM_OPTIONS_JSON, writeJson(req.enumOptions()));
        if (req.defaultValue() != null) upd = upd.set(CustomFieldDefs.CUSTOM_FIELD_DEFS.DEFAULT_VALUE, req.defaultValue());
        if (req.showOnCard() != null) upd = upd.set(CustomFieldDefs.CUSTOM_FIELD_DEFS.SHOW_ON_CARD, req.showOnCard() ? 1 : 0);
        if (req.displayOrder() != null) upd = upd.set(CustomFieldDefs.CUSTOM_FIELD_DEFS.DISPLAY_ORDER, req.displayOrder());
        upd.where(CustomFieldDefs.CUSTOM_FIELD_DEFS.ID.eq(id)).execute();

        audit.record(AuditAction.CUSTOM_FIELD_UPDATED, "INFO", principal, "CUSTOM_FIELD_DEF", id, ip, ua, Map.of("action", "UPDATE"));
        return toDefView(writeDsl.selectFrom(CustomFieldDefs.CUSTOM_FIELD_DEFS).where(CustomFieldDefs.CUSTOM_FIELD_DEFS.ID.eq(id)).fetchOne());
    }

    @Transactional
    public void deleteDef(YolkPrincipal principal, String id, String ip, String ua) {
        requireAdminOrMetadataConfig(principal);
        writeDsl.deleteFrom(CustomFieldDefs.CUSTOM_FIELD_DEFS).where(CustomFieldDefs.CUSTOM_FIELD_DEFS.ID.eq(id)).execute();
        catalogService.invalidateMagicShelfCachesOn(writeDsl);
        audit.record(AuditAction.CUSTOM_FIELD_UPDATED, "WARN", principal, "CUSTOM_FIELD_DEF", id, ip, ua, Map.of("action", "DELETE"));
    }

    public List<WorkCustomValueView> getWorkValues(String workId) {
        return loadWorkValuesOn(readDsl, workId);
    }

    @Transactional
    public List<WorkCustomValueView> setWorkValues(YolkPrincipal principal, String workId, List<SetWorkCustomValueInput> inputs, String ip, String ua) {
        if (principal == null || !principal.has(Permission.CAN_EDIT_METADATA)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Missing CAN_EDIT_METADATA permission");
        }
        if (!writeDsl.fetchExists(Works.WORKS, Works.WORKS.ID.eq(workId))) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Work not found");
        }
        String now = Instant.now().toString();

        for (SetWorkCustomValueInput in : inputs == null ? List.<SetWorkCustomValueInput>of() : inputs) {
            CustomFieldDefsRecord def = null;
            if (in.fieldId() != null && !in.fieldId().isBlank()) {
                def = writeDsl.selectFrom(CustomFieldDefs.CUSTOM_FIELD_DEFS)
                        .where(CustomFieldDefs.CUSTOM_FIELD_DEFS.ID.eq(in.fieldId())).fetchOne();
            } else if (in.slug() != null && !in.slug().isBlank()) {
                def = writeDsl.selectFrom(CustomFieldDefs.CUSTOM_FIELD_DEFS)
                        .where(CustomFieldDefs.CUSTOM_FIELD_DEFS.SLUG.eq(in.slug().trim().toLowerCase(Locale.ROOT))).fetchOne();
            }
            if (def == null) {
                throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Custom field definition not found");
            }

            boolean clearing = (in.valueText() == null || in.valueText().isBlank())
                    && in.valueNum() == null && in.valueBool() == null
                    && (in.valueList() == null || in.valueList().isEmpty());
            if (clearing) {
                writeDsl.deleteFrom(WorkCustomValues.WORK_CUSTOM_VALUES)
                        .where(WorkCustomValues.WORK_CUSTOM_VALUES.WORK_ID.eq(workId)
                                .and(WorkCustomValues.WORK_CUSTOM_VALUES.FIELD_ID.eq(def.getId())))
                        .execute();
                continue;
            }

            String valText = in.valueText();
            Double valNum = in.valueNum();
            Integer valBool = null;
            String valJson = null;

            switch (def.getFieldType()) {
                case "INT" -> {
                    double d = valNum != null ? valNum : Double.parseDouble(valText.trim());
                    long i = Math.round(d);
                    valNum = (double) i;
                    valText = String.valueOf(i);
                }
                case "FLOAT", "RATING" -> {
                    double d = valNum != null ? valNum : Double.parseDouble(valText.trim().replace(',', '.'));
                    if ("RATING".equals(def.getFieldType())) d = Math.max(0.0, Math.min(5.0, d));
                    valNum = d;
                    valText = String.valueOf(d);
                }
                case "BOOL" -> {
                    boolean b = in.valueBool() != null ? in.valueBool()
                            : ("true".equalsIgnoreCase(valText) || "1".equals(valText));
                    valBool = b ? 1 : 0;
                    valText = b ? "true" : "false";
                }
                case "ENUM" -> {
                    List<String> allowed = readStringList(def.getEnumOptionsJson());
                    String chosen = valText == null ? "" : valText.trim();
                    if (!allowed.isEmpty() && allowed.stream().noneMatch(o -> o.equalsIgnoreCase(chosen))) {
                        throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                                "Value '" + chosen + "' not in allowed ENUM options for " + def.getSlug());
                    }
                    valText = chosen;
                }
                case "MULTI_TEXT" -> {
                    List<String> list = in.valueList() != null ? in.valueList()
                            : java.util.Arrays.stream((valText == null ? "" : valText).split(","))
                            .map(String::trim).filter(s -> !s.isEmpty()).distinct().toList();
                    valJson = writeJson(list);
                    valText = String.join(", ", list);
                }
                default -> valText = valText == null ? "" : valText.trim();
            }

            writeDsl.insertInto(WorkCustomValues.WORK_CUSTOM_VALUES)
                    .set(WorkCustomValues.WORK_CUSTOM_VALUES.WORK_ID, workId)
                    .set(WorkCustomValues.WORK_CUSTOM_VALUES.FIELD_ID, def.getId())
                    .set(WorkCustomValues.WORK_CUSTOM_VALUES.VALUE_TEXT, valText)
                    .set(WorkCustomValues.WORK_CUSTOM_VALUES.VALUE_NUM, valNum)
                    .set(WorkCustomValues.WORK_CUSTOM_VALUES.VALUE_BOOL, valBool)
                    .set(WorkCustomValues.WORK_CUSTOM_VALUES.VALUE_JSON, valJson)
                    .set(WorkCustomValues.WORK_CUSTOM_VALUES.UPDATED_AT, now)
                    .onConflict(WorkCustomValues.WORK_CUSTOM_VALUES.WORK_ID, WorkCustomValues.WORK_CUSTOM_VALUES.FIELD_ID)
                    .doUpdate()
                    .set(WorkCustomValues.WORK_CUSTOM_VALUES.VALUE_TEXT, valText)
                    .set(WorkCustomValues.WORK_CUSTOM_VALUES.VALUE_NUM, valNum)
                    .set(WorkCustomValues.WORK_CUSTOM_VALUES.VALUE_BOOL, valBool)
                    .set(WorkCustomValues.WORK_CUSTOM_VALUES.VALUE_JSON, valJson)
                    .set(WorkCustomValues.WORK_CUSTOM_VALUES.UPDATED_AT, now)
                    .execute();
        }

        catalogService.invalidateMagicShelfCachesOn(writeDsl);
        audit.record(AuditAction.CUSTOM_FIELD_UPDATED, "INFO", principal, "WORK", workId, ip, ua, Map.of("updatedFields", inputs == null ? 0 : inputs.size()));
        return loadWorkValuesOn(writeDsl, workId);
    }

    private List<WorkCustomValueView> loadWorkValuesOn(DSLContext dsl, String workId) {
        List<CustomFieldDefsRecord> defs = dsl.selectFrom(CustomFieldDefs.CUSTOM_FIELD_DEFS)
                .orderBy(CustomFieldDefs.CUSTOM_FIELD_DEFS.DISPLAY_ORDER.asc(), CustomFieldDefs.CUSTOM_FIELD_DEFS.LABEL.asc())
                .fetch();
        Map<String, WorkCustomValuesRecord> valuesByField = dsl.selectFrom(WorkCustomValues.WORK_CUSTOM_VALUES)
                .where(WorkCustomValues.WORK_CUSTOM_VALUES.WORK_ID.eq(workId))
                .fetchMap(WorkCustomValues.WORK_CUSTOM_VALUES.FIELD_ID);

        List<WorkCustomValueView> out = new ArrayList<>();
        for (var def : defs) {
            WorkCustomValuesRecord v = valuesByField.get(def.getId());
            out.add(new WorkCustomValueView(
                    def.getId(), def.getSlug(), def.getLabel(), def.getFieldType(),
                    readStringList(def.getEnumOptionsJson()),
                    v != null ? v.getValueText() : null,
                    v != null ? v.getValueNum() : null,
                    v != null && v.getValueBool() != null ? v.getValueBool() == 1 : null,
                    v != null && v.getValueJson() != null ? readStringList(v.getValueJson()) : List.of()
            ));
        }
        return out;
    }

    private CustomFieldDefView toDefView(CustomFieldDefsRecord r) {
        return new CustomFieldDefView(
                r.getId(), r.getSlug(), r.getLabel(), r.getFieldType(), r.getDescription(),
                readStringList(r.getEnumOptionsJson()), r.getDefaultValue(),
                r.getShowOnCard() != null && r.getShowOnCard() == 1,
                r.getDisplayOrder() == null ? 0 : r.getDisplayOrder(),
                r.getCreatedAt()
        );
    }

    private String normalizeSlug(String raw) {
        String s = raw.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_]+", "_").replaceAll("^_+|_+$", "");
        if (s.isEmpty() || !s.matches("^[a-z][a-z0-9_]{0,63}$")) {
            s = "cf_" + (s.isEmpty() ? UUID.randomUUID().toString().substring(0, 6) : s);
        }
        return s;
    }

    private String writeJson(Object obj) {
        try {
            return objectMapper.writeValueAsString(obj);
        } catch (Exception e) {
            return "[]";
        }
    }

    private List<String> readStringList(String json) {
        if (json == null || json.isBlank()) return List.of();
        try {
            return objectMapper.readValue(json, new TypeReference<>() {});
        } catch (Exception e) {
            return List.of();
        }
    }

    private void requireAdminOrMetadataConfig(YolkPrincipal principal) {
        if (principal == null || (!principal.isAdmin() && !principal.has(Permission.CAN_MANAGE_METADATA_CONFIG))) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Missing CAN_MANAGE_METADATA_CONFIG permission");
        }
    }
}
