package eu.pajonti.yolk.readers;

import eu.pajonti.yolk.catalog.CatalogSecurityScope;
import eu.pajonti.yolk.jooq.tables.NotebookEntries;
import eu.pajonti.yolk.jooq.tables.Works;
import eu.pajonti.yolk.jooq.tables.records.NotebookEntriesRecord;
import eu.pajonti.yolk.security.YolkPrincipal;
import org.jooq.Condition;
import org.jooq.DSLContext;
import org.jooq.impl.DSL;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Unified Reading Notebook consolidating highlights, notes, bookmarks and PDF annotations across
 * EPUB, PDF, CBX and Audio with Markdown & JSON export (REQ-08-03).
 */
@Service
public class NotebookService {

    private static final Set<String> VALID_ENTRY_TYPES = Set.of("HIGHLIGHT", "NOTE", "BOOKMARK", "PDF_ANNOTATION");
    private static final Set<String> VALID_ANCHOR_TYPES = Set.of("CFI", "PAGE", "AUDIO_MS", "PDF_JSON");

    public record NotebookEntryView(
            String id,
            String workId,
            String workTitle,
            String workAuthors,
            String mediaFileId,
            String entryType,
            String anchorType,
            String anchorValue,
            Integer trackIndex,
            String selectedText,
            String noteContent,
            String title,
            String style,
            String color,
            String chapterTitle,
            int priority,
            int version,
            String createdAt,
            String updatedAt
    ) {}

    public record CreateNotebookEntryInput(
            String workId,
            String mediaFileId,
            String entryType,
            String anchorType,
            String anchorValue,
            Integer trackIndex,
            String selectedText,
            String noteContent,
            String title,
            String style,
            String color,
            String chapterTitle,
            Integer priority
    ) {}

    public record UpdateNotebookEntryInput(
            String selectedText,
            String noteContent,
            String title,
            String style,
            String color,
            String chapterTitle,
            Integer priority
    ) {}

    private final DSLContext readDsl;
    private final DSLContext writeDsl;
    private final CatalogSecurityScope securityScope;
    private final ReaderFileResolver fileResolver;

    public NotebookService(
            @Qualifier("readDsl") DSLContext readDsl,
            @Qualifier("writeDsl") DSLContext writeDsl,
            CatalogSecurityScope securityScope,
            ReaderFileResolver fileResolver
    ) {
        this.readDsl = readDsl;
        this.writeDsl = writeDsl;
        this.securityScope = securityScope;
        this.fileResolver = fileResolver;
    }

    public List<NotebookEntryView> listEntries(YolkPrincipal principal, String workId, String entryType, String query) {
        return listEntriesOn(readDsl, principal, workId, entryType, query);
    }

    @Transactional
    public NotebookEntryView create(YolkPrincipal principal, CreateNotebookEntryInput input) {
        if (input == null || input.workId() == null || input.workId().isBlank() || input.anchorValue() == null || input.anchorValue().isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "workId and anchorValue are required");
        }
        fileResolver.assertWorkVisible(principal, input.workId());

        String type = input.entryType() == null ? "NOTE" : input.entryType().trim().toUpperCase(Locale.ROOT);
        if (!VALID_ENTRY_TYPES.contains(type)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unsupported entryType: " + type);
        }
        String anchor = input.anchorType() == null ? "CFI" : input.anchorType().trim().toUpperCase(Locale.ROOT);
        if (!VALID_ANCHOR_TYPES.contains(anchor)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unsupported anchorType: " + anchor);
        }

        String id = UUID.randomUUID().toString();
        String now = Instant.now().toString();
        writeDsl.insertInto(NotebookEntries.NOTEBOOK_ENTRIES)
                .set(NotebookEntries.NOTEBOOK_ENTRIES.ID, id)
                .set(NotebookEntries.NOTEBOOK_ENTRIES.USER_ID, principal.userId())
                .set(NotebookEntries.NOTEBOOK_ENTRIES.WORK_ID, input.workId())
                .set(NotebookEntries.NOTEBOOK_ENTRIES.MEDIA_FILE_ID, input.mediaFileId())
                .set(NotebookEntries.NOTEBOOK_ENTRIES.ENTRY_TYPE, type)
                .set(NotebookEntries.NOTEBOOK_ENTRIES.ANCHOR_TYPE, anchor)
                .set(NotebookEntries.NOTEBOOK_ENTRIES.ANCHOR_VALUE, input.anchorValue())
                .set(NotebookEntries.NOTEBOOK_ENTRIES.TRACK_INDEX, input.trackIndex())
                .set(NotebookEntries.NOTEBOOK_ENTRIES.SELECTED_TEXT, input.selectedText())
                .set(NotebookEntries.NOTEBOOK_ENTRIES.NOTE_CONTENT, input.noteContent())
                .set(NotebookEntries.NOTEBOOK_ENTRIES.TITLE, input.title())
                .set(NotebookEntries.NOTEBOOK_ENTRIES.STYLE, input.style() == null || input.style().isBlank() ? "highlight" : input.style().trim())
                .set(NotebookEntries.NOTEBOOK_ENTRIES.COLOR, input.color() == null || input.color().isBlank() ? "amber" : input.color().trim())
                .set(NotebookEntries.NOTEBOOK_ENTRIES.CHAPTER_TITLE, input.chapterTitle())
                .set(NotebookEntries.NOTEBOOK_ENTRIES.PRIORITY, input.priority() == null ? 0 : input.priority())
                .set(NotebookEntries.NOTEBOOK_ENTRIES.VERSION, 1)
                .set(NotebookEntries.NOTEBOOK_ENTRIES.CREATED_AT, now)
                .set(NotebookEntries.NOTEBOOK_ENTRIES.UPDATED_AT, now)
                .execute();

        return getEntryByIdOn(writeDsl, principal.userId(), id);
    }

    @Transactional
    public NotebookEntryView update(YolkPrincipal principal, String id, UpdateNotebookEntryInput input) {
        NotebookEntriesRecord rec = writeDsl.selectFrom(NotebookEntries.NOTEBOOK_ENTRIES)
                .where(NotebookEntries.NOTEBOOK_ENTRIES.ID.eq(id)
                        .and(NotebookEntries.NOTEBOOK_ENTRIES.USER_ID.eq(principal.userId())))
                .fetchOne();
        if (rec == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Notebook entry not found");
        }
        var upd = writeDsl.update(NotebookEntries.NOTEBOOK_ENTRIES)
                .set(NotebookEntries.NOTEBOOK_ENTRIES.VERSION, rec.getVersion() + 1)
                .set(NotebookEntries.NOTEBOOK_ENTRIES.UPDATED_AT, Instant.now().toString());
        if (input.selectedText() != null) upd = upd.set(NotebookEntries.NOTEBOOK_ENTRIES.SELECTED_TEXT, input.selectedText());
        if (input.noteContent() != null) upd = upd.set(NotebookEntries.NOTEBOOK_ENTRIES.NOTE_CONTENT, input.noteContent());
        if (input.title() != null) upd = upd.set(NotebookEntries.NOTEBOOK_ENTRIES.TITLE, input.title());
        if (input.style() != null && !input.style().isBlank()) upd = upd.set(NotebookEntries.NOTEBOOK_ENTRIES.STYLE, input.style());
        if (input.color() != null && !input.color().isBlank()) upd = upd.set(NotebookEntries.NOTEBOOK_ENTRIES.COLOR, input.color());
        if (input.chapterTitle() != null) upd = upd.set(NotebookEntries.NOTEBOOK_ENTRIES.CHAPTER_TITLE, input.chapterTitle());
        if (input.priority() != null) upd = upd.set(NotebookEntries.NOTEBOOK_ENTRIES.PRIORITY, input.priority());
        upd.where(NotebookEntries.NOTEBOOK_ENTRIES.ID.eq(id)).execute();

        return getEntryByIdOn(writeDsl, principal.userId(), id);
    }

    @Transactional
    public void delete(YolkPrincipal principal, String id) {
        int deleted = writeDsl.deleteFrom(NotebookEntries.NOTEBOOK_ENTRIES)
                .where(NotebookEntries.NOTEBOOK_ENTRIES.ID.eq(id)
                        .and(NotebookEntries.NOTEBOOK_ENTRIES.USER_ID.eq(principal.userId())))
                .execute();
        if (deleted == 0) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Notebook entry not found");
        }
    }

    public String exportMarkdown(YolkPrincipal principal, String workId) {
        List<NotebookEntryView> entries = listEntries(principal, workId, null, null);
        Map<String, List<NotebookEntryView>> byWork = new LinkedHashMap<>();
        for (NotebookEntryView e : entries) {
            byWork.computeIfAbsent(e.workId(), k -> new ArrayList<>()).add(e);
        }

        StringBuilder sb = new StringBuilder();
        sb.append("# Yolk Reading Notebook\n\n");
        if (byWork.isEmpty()) {
            sb.append("_No entries yet._\n");
            return sb.toString();
        }
        for (List<NotebookEntryView> list : byWork.values()) {
            NotebookEntryView first = list.getFirst();
            sb.append("## ").append(first.workTitle());
            if (first.workAuthors() != null && !first.workAuthors().isBlank()) {
                sb.append(" — ").append(first.workAuthors());
            }
            sb.append("\n\n");
            for (NotebookEntryView e : list) {
                if (e.chapterTitle() != null && !e.chapterTitle().isBlank()) {
                    sb.append("### ").append(e.chapterTitle()).append("\n");
                }
                sb.append("- **[").append(e.entryType()).append("]**");
                if (e.title() != null && !e.title().isBlank()) {
                    sb.append(" ").append(e.title());
                }
                sb.append(" (`").append(e.anchorType()).append(": ").append(e.anchorValue()).append("`)\n");
                if (e.selectedText() != null && !e.selectedText().isBlank()) {
                    sb.append("  > ").append(e.selectedText().replace("\n", "\n  > ")).append("\n");
                }
                if (e.noteContent() != null && !e.noteContent().isBlank()) {
                    sb.append("  ").append(e.noteContent()).append("\n");
                }
                sb.append("\n");
            }
        }
        return sb.toString();
    }

    private List<NotebookEntryView> listEntriesOn(DSLContext dsl, YolkPrincipal principal, String workId, String entryType, String query) {
        Condition cond = NotebookEntries.NOTEBOOK_ENTRIES.USER_ID.eq(principal.userId())
                .and(securityScope.visibleWorksCondition(principal));
        if (workId != null && !workId.isBlank()) {
            cond = cond.and(NotebookEntries.NOTEBOOK_ENTRIES.WORK_ID.eq(workId));
        }
        if (entryType != null && !entryType.isBlank()) {
            cond = cond.and(NotebookEntries.NOTEBOOK_ENTRIES.ENTRY_TYPE.eq(entryType.trim().toUpperCase(Locale.ROOT)));
        }
        if (query != null && !query.isBlank()) {
            String like = "%" + query.trim().toLowerCase(Locale.ROOT) + "%";
            cond = cond.and(
                    DSL.lower(DSL.coalesce(NotebookEntries.NOTEBOOK_ENTRIES.SELECTED_TEXT, "")).like(like)
                            .or(DSL.lower(DSL.coalesce(NotebookEntries.NOTEBOOK_ENTRIES.NOTE_CONTENT, "")).like(like))
                            .or(DSL.lower(DSL.coalesce(NotebookEntries.NOTEBOOK_ENTRIES.TITLE, "")).like(like))
                            .or(DSL.lower(Works.WORKS.TITLE).like(like))
            );
        }

        return dsl.select(
                        NotebookEntries.NOTEBOOK_ENTRIES.ID,
                        NotebookEntries.NOTEBOOK_ENTRIES.WORK_ID,
                        Works.WORKS.TITLE,
                        Works.WORKS.FTS_AUTHORS_TEXT,
                        NotebookEntries.NOTEBOOK_ENTRIES.MEDIA_FILE_ID,
                        NotebookEntries.NOTEBOOK_ENTRIES.ENTRY_TYPE,
                        NotebookEntries.NOTEBOOK_ENTRIES.ANCHOR_TYPE,
                        NotebookEntries.NOTEBOOK_ENTRIES.ANCHOR_VALUE,
                        NotebookEntries.NOTEBOOK_ENTRIES.TRACK_INDEX,
                        NotebookEntries.NOTEBOOK_ENTRIES.SELECTED_TEXT,
                        NotebookEntries.NOTEBOOK_ENTRIES.NOTE_CONTENT,
                        NotebookEntries.NOTEBOOK_ENTRIES.TITLE,
                        NotebookEntries.NOTEBOOK_ENTRIES.STYLE,
                        NotebookEntries.NOTEBOOK_ENTRIES.COLOR,
                        NotebookEntries.NOTEBOOK_ENTRIES.CHAPTER_TITLE,
                        NotebookEntries.NOTEBOOK_ENTRIES.PRIORITY,
                        NotebookEntries.NOTEBOOK_ENTRIES.VERSION,
                        NotebookEntries.NOTEBOOK_ENTRIES.CREATED_AT,
                        NotebookEntries.NOTEBOOK_ENTRIES.UPDATED_AT
                )
                .from(NotebookEntries.NOTEBOOK_ENTRIES)
                .join(Works.WORKS).on(Works.WORKS.ID.eq(NotebookEntries.NOTEBOOK_ENTRIES.WORK_ID))
                .where(cond)
                .orderBy(NotebookEntries.NOTEBOOK_ENTRIES.CREATED_AT.desc())
                .limit(500)
                .fetch(r -> new NotebookEntryView(
                        r.value1(), r.value2(), r.value3(), r.value4(), r.value5(),
                        r.value6(), r.value7(), r.value8(), r.value9(), r.value10(),
                        r.value11(), r.value12(), r.value13(), r.value14(), r.value15(),
                        r.value16(), r.value17(), r.value18(), r.value19()
                ));
    }

    private NotebookEntryView getEntryByIdOn(DSLContext dsl, String userId, String id) {
        return dsl.select(
                        NotebookEntries.NOTEBOOK_ENTRIES.ID,
                        NotebookEntries.NOTEBOOK_ENTRIES.WORK_ID,
                        Works.WORKS.TITLE,
                        Works.WORKS.FTS_AUTHORS_TEXT,
                        NotebookEntries.NOTEBOOK_ENTRIES.MEDIA_FILE_ID,
                        NotebookEntries.NOTEBOOK_ENTRIES.ENTRY_TYPE,
                        NotebookEntries.NOTEBOOK_ENTRIES.ANCHOR_TYPE,
                        NotebookEntries.NOTEBOOK_ENTRIES.ANCHOR_VALUE,
                        NotebookEntries.NOTEBOOK_ENTRIES.TRACK_INDEX,
                        NotebookEntries.NOTEBOOK_ENTRIES.SELECTED_TEXT,
                        NotebookEntries.NOTEBOOK_ENTRIES.NOTE_CONTENT,
                        NotebookEntries.NOTEBOOK_ENTRIES.TITLE,
                        NotebookEntries.NOTEBOOK_ENTRIES.STYLE,
                        NotebookEntries.NOTEBOOK_ENTRIES.COLOR,
                        NotebookEntries.NOTEBOOK_ENTRIES.CHAPTER_TITLE,
                        NotebookEntries.NOTEBOOK_ENTRIES.PRIORITY,
                        NotebookEntries.NOTEBOOK_ENTRIES.VERSION,
                        NotebookEntries.NOTEBOOK_ENTRIES.CREATED_AT,
                        NotebookEntries.NOTEBOOK_ENTRIES.UPDATED_AT
                )
                .from(NotebookEntries.NOTEBOOK_ENTRIES)
                .join(Works.WORKS).on(Works.WORKS.ID.eq(NotebookEntries.NOTEBOOK_ENTRIES.WORK_ID))
                .where(NotebookEntries.NOTEBOOK_ENTRIES.ID.eq(id)
                        .and(NotebookEntries.NOTEBOOK_ENTRIES.USER_ID.eq(userId)))
                .fetchOne(r -> new NotebookEntryView(
                        r.value1(), r.value2(), r.value3(), r.value4(), r.value5(),
                        r.value6(), r.value7(), r.value8(), r.value9(), r.value10(),
                        r.value11(), r.value12(), r.value13(), r.value14(), r.value15(),
                        r.value16(), r.value17(), r.value18(), r.value19()
                ));
    }
}
