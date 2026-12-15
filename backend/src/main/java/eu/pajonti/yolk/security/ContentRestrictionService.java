package eu.pajonti.yolk.security;

import eu.pajonti.yolk.jooq.tables.ContentRestrictions;
import org.jooq.DSLContext;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;

@Service
public class ContentRestrictionService {

    public enum RestrictionType {
        LIBRARY, CATEGORY, TAG, MOOD, EXPLICIT, AGE_RATING, CUSTOM_FIELD
    }

    public enum RestrictionMode {
        ALLOW_ONLY, EXCLUDE
    }

    public record RestrictionRule(
            String id,
            RestrictionType type,
            RestrictionMode mode,
            String targetValue
    ) {}

    private final DSLContext writeDsl;
    private final DSLContext readDsl;

    public ContentRestrictionService(
            @Qualifier("writeDsl") DSLContext writeDsl,
            @Qualifier("readDsl") DSLContext readDsl
    ) {
        this.writeDsl = writeDsl;
        this.readDsl = readDsl;
    }

    public List<RestrictionRule> listForUser(String userId) {
        return readDsl.selectFrom(ContentRestrictions.CONTENT_RESTRICTIONS)
                .where(ContentRestrictions.CONTENT_RESTRICTIONS.USER_ID.eq(userId))
                .fetch(r -> new RestrictionRule(
                        r.getId(),
                        RestrictionType.valueOf(r.getRestrictionType()),
                        RestrictionMode.valueOf(r.getMode()),
                        r.getTargetValue()
                ));
    }

    @Transactional
    public List<RestrictionRule> replaceForUser(String userId, List<RestrictionRule> rules) {
        writeDsl.deleteFrom(ContentRestrictions.CONTENT_RESTRICTIONS)
                .where(ContentRestrictions.CONTENT_RESTRICTIONS.USER_ID.eq(userId))
                .execute();

        String now = Instant.now().toString();
        if (rules != null) {
            for (RestrictionRule rule : rules) {
                writeDsl.insertInto(ContentRestrictions.CONTENT_RESTRICTIONS)
                        .set(ContentRestrictions.CONTENT_RESTRICTIONS.ID, UUID.randomUUID().toString())
                        .set(ContentRestrictions.CONTENT_RESTRICTIONS.USER_ID, userId)
                        .set(ContentRestrictions.CONTENT_RESTRICTIONS.RESTRICTION_TYPE, rule.type().name())
                        .set(ContentRestrictions.CONTENT_RESTRICTIONS.MODE, rule.mode().name())
                        .set(ContentRestrictions.CONTENT_RESTRICTIONS.TARGET_VALUE, rule.targetValue().trim())
                        .set(ContentRestrictions.CONTENT_RESTRICTIONS.CREATED_AT, now)
                        .execute();
            }
        }
        return writeDsl.selectFrom(ContentRestrictions.CONTENT_RESTRICTIONS)
                .where(ContentRestrictions.CONTENT_RESTRICTIONS.USER_ID.eq(userId))
                .fetch(r -> new RestrictionRule(
                        r.getId(),
                        RestrictionType.valueOf(r.getRestrictionType()),
                        RestrictionMode.valueOf(r.getMode()),
                        r.getTargetValue()
                ));
    }

    /**
     * Evaluates whether a candidate item with a given set of values for a dimension is allowed for this user.
     */
    public boolean isAllowed(List<RestrictionRule> rules, RestrictionType type, Set<String> itemValues) {
        List<RestrictionRule> typed = rules.stream().filter(r -> r.type() == type).toList();
        if (typed.isEmpty()) {
            return true;
        }
        List<String> excludes = typed.stream().filter(r -> r.mode() == RestrictionMode.EXCLUDE).map(RestrictionRule::targetValue).toList();
        for (String val : itemValues) {
            if (excludes.stream().anyMatch(ex -> ex.equalsIgnoreCase(val))) {
                return false;
            }
        }
        List<String> allows = typed.stream().filter(r -> r.mode() == RestrictionMode.ALLOW_ONLY).map(RestrictionRule::targetValue).toList();
        if (!allows.isEmpty()) {
            return itemValues.stream().anyMatch(val -> allows.stream().anyMatch(al -> al.equalsIgnoreCase(val)));
        }
        return true;
    }
}
