package eu.pajonti.yolk.ingestion.extractors;

import eu.pajonti.yolk.shared.CoverStorageService;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Unified mutable builder/DTO returned by embedded & sidecar extractors.
 */
public class ExtractedMetadata {

    public record ComicInfoData(
            String issueNumber,
            String volumeName,
            Integer volumeNumber,
            String storyArc,
            String storyArcNumber,
            String alternateSeries,
            String alternateIssue,
            String imprint,
            String comicFormat,
            boolean blackAndWhite,
            boolean manga,
            String readingDirection,
            String webLink,
            String notes
    ) {}

    private String title;
    private String subtitle;
    private String description;
    private final Set<String> authors = new LinkedHashSet<>();
    private final Set<String> narrators = new LinkedHashSet<>();
    private final Map<String, Set<String>> comicCreatorsByRole = new LinkedHashMap<>();
    private String publisher;
    private String publishedDate;
    private Integer publishedYear;
    private String language;
    private Integer pageCount;
    private String isbn10;
    private String isbn13;
    private String asin;
    private String seriesName;
    private String seriesPositionStr;
    private Double seriesPositionNum;
    private final Set<String> categories = new LinkedHashSet<>();
    private final Set<String> tags = new LinkedHashSet<>();
    private final Set<String> moods = new LinkedHashSet<>();
    private final Set<String> comicCharacters = new LinkedHashSet<>();
    private final Set<String> comicTeams = new LinkedHashSet<>();
    private final Set<String> comicLocations = new LinkedHashSet<>();
    private boolean explicit;
    private boolean abridged;
    private Integer ageRating;
    private String contentRating;
    private boolean fixedLayout;
    private Double durationSeconds;
    private Integer bitrate;
    private Integer sampleRate;
    private Integer channels;
    private String codec;
    private int chapterCount;
    private String chaptersJson = "[]";
    private String audioTracksJson = "[]";
    private ComicInfoData comicInfo;
    private byte[] coverBytes;
    private CoverStorageService.CoverSlot coverSlot = CoverStorageService.CoverSlot.BOOK;

    public String getTitle() { return title; }
    public void setTitle(String title) { this.title = clean(title); }
    public String getSubtitle() { return subtitle; }
    public void setSubtitle(String subtitle) { this.subtitle = clean(subtitle); }
    public String getDescription() { return description; }
    public void setDescription(String description) { this.description = clean(description); }
    public Set<String> getAuthors() { return authors; }
    public void addAuthor(String author) { addClean(authors, author); }
    public Set<String> getNarrators() { return narrators; }
    public void addNarrator(String narrator) { addClean(narrators, narrator); }
    public Map<String, Set<String>> getComicCreatorsByRole() { return comicCreatorsByRole; }
    public void addComicCreator(String role, String name) {
        String c = clean(name);
        if (c != null && role != null && !role.isBlank()) {
            comicCreatorsByRole.computeIfAbsent(role.toUpperCase(), k -> new LinkedHashSet<>()).add(c);
        }
    }
    public String getPublisher() { return publisher; }
    public void setPublisher(String publisher) { this.publisher = clean(publisher); }
    public String getPublishedDate() { return publishedDate; }
    public void setPublishedDate(String publishedDate) {
        this.publishedDate = clean(publishedDate);
        if (this.publishedYear == null && this.publishedDate != null) {
            var m = java.util.regex.Pattern.compile("(1\\d{3}|20\\d{2})").matcher(this.publishedDate);
            if (m.find()) {
                this.publishedYear = Integer.parseInt(m.group(1));
            }
        }
    }
    public Integer getPublishedYear() { return publishedYear; }
    public void setPublishedYear(Integer publishedYear) { this.publishedYear = publishedYear; }
    public String getLanguage() { return language; }
    public void setLanguage(String language) { this.language = clean(language); }
    public Integer getPageCount() { return pageCount; }
    public void setPageCount(Integer pageCount) { this.pageCount = pageCount; }
    public String getIsbn10() { return isbn10; }
    public void setIsbn10(String isbn10) { this.isbn10 = clean(isbn10); }
    public String getIsbn13() { return isbn13; }
    public void setIsbn13(String isbn13) { this.isbn13 = clean(isbn13); }
    public String getAsin() { return asin; }
    public void setAsin(String asin) { this.asin = clean(asin); }
    public String getSeriesName() { return seriesName; }
    public void setSeriesName(String seriesName) { this.seriesName = clean(seriesName); }
    public String getSeriesPositionStr() { return seriesPositionStr; }
    public void setSeriesPositionStr(String seriesPositionStr) {
        this.seriesPositionStr = clean(seriesPositionStr);
        if (this.seriesPositionStr != null) {
            try {
                this.seriesPositionNum = Double.parseDouble(this.seriesPositionStr.replace(',', '.'));
            } catch (NumberFormatException ignored) {
                // Keep non-numeric position string
            }
        }
    }
    public Double getSeriesPositionNum() { return seriesPositionNum; }
    public Set<String> getCategories() { return categories; }
    public void addCategory(String cat) { addClean(categories, cat); }
    public Set<String> getTags() { return tags; }
    public void addTag(String tag) { addClean(tags, tag); }
    public Set<String> getMoods() { return moods; }
    public void addMood(String mood) { addClean(moods, mood); }
    public Set<String> getComicCharacters() { return comicCharacters; }
    public void addComicCharacter(String v) { addClean(comicCharacters, v); }
    public Set<String> getComicTeams() { return comicTeams; }
    public void addComicTeam(String v) { addClean(comicTeams, v); }
    public Set<String> getComicLocations() { return comicLocations; }
    public void addComicLocation(String v) { addClean(comicLocations, v); }
    public boolean isExplicit() { return explicit; }
    public void setExplicit(boolean explicit) { this.explicit = explicit; }
    public boolean isAbridged() { return abridged; }
    public void setAbridged(boolean abridged) { this.abridged = abridged; }
    public Integer getAgeRating() { return ageRating; }
    public void setAgeRating(Integer ageRating) { this.ageRating = ageRating; }
    public String getContentRating() { return contentRating; }
    public void setContentRating(String contentRating) { this.contentRating = clean(contentRating); }
    public boolean isFixedLayout() { return fixedLayout; }
    public void setFixedLayout(boolean fixedLayout) { this.fixedLayout = fixedLayout; }
    public Double getDurationSeconds() { return durationSeconds; }
    public void setDurationSeconds(Double durationSeconds) { this.durationSeconds = durationSeconds; }
    public Integer getBitrate() { return bitrate; }
    public void setBitrate(Integer bitrate) { this.bitrate = bitrate; }
    public Integer getSampleRate() { return sampleRate; }
    public void setSampleRate(Integer sampleRate) { this.sampleRate = sampleRate; }
    public Integer getChannels() { return channels; }
    public void setChannels(Integer channels) { this.channels = channels; }
    public String getCodec() { return codec; }
    public void setCodec(String codec) { this.codec = clean(codec); }
    public int getChapterCount() { return chapterCount; }
    public void setChapterCount(int chapterCount) { this.chapterCount = chapterCount; }
    public String getChaptersJson() { return chaptersJson; }
    public void setChaptersJson(String chaptersJson) { if (chaptersJson != null) this.chaptersJson = chaptersJson; }
    public String getAudioTracksJson() { return audioTracksJson; }
    public void setAudioTracksJson(String audioTracksJson) { if (audioTracksJson != null) this.audioTracksJson = audioTracksJson; }
    public ComicInfoData getComicInfo() { return comicInfo; }
    public void setComicInfo(ComicInfoData comicInfo) { this.comicInfo = comicInfo; }
    public byte[] getCoverBytes() { return coverBytes; }
    public void setCoverBytes(byte[] coverBytes) { this.coverBytes = coverBytes; }
    public CoverStorageService.CoverSlot getCoverSlot() { return coverSlot; }
    public void setCoverSlot(CoverStorageService.CoverSlot coverSlot) { this.coverSlot = coverSlot; }

    /**
     * Fill-missing merge: higher-priority values already set on `this` are preserved.
     */
    public void mergeMissingFrom(ExtractedMetadata fallback) {
        if (fallback == null) return;
        if (title == null) title = fallback.title;
        if (subtitle == null) subtitle = fallback.subtitle;
        if (description == null) description = fallback.description;
        if (authors.isEmpty()) authors.addAll(fallback.authors);
        if (narrators.isEmpty()) narrators.addAll(fallback.narrators);
        if (comicCreatorsByRole.isEmpty()) comicCreatorsByRole.putAll(fallback.comicCreatorsByRole);
        if (publisher == null) publisher = fallback.publisher;
        if (publishedDate == null) publishedDate = fallback.publishedDate;
        if (publishedYear == null) publishedYear = fallback.publishedYear;
        if (language == null) language = fallback.language;
        if (pageCount == null) pageCount = fallback.pageCount;
        if (isbn10 == null) isbn10 = fallback.isbn10;
        if (isbn13 == null) isbn13 = fallback.isbn13;
        if (asin == null) asin = fallback.asin;
        if (seriesName == null) {
            seriesName = fallback.seriesName;
            seriesPositionStr = fallback.seriesPositionStr;
            seriesPositionNum = fallback.seriesPositionNum;
        }
        if (categories.isEmpty()) categories.addAll(fallback.categories);
        if (tags.isEmpty()) tags.addAll(fallback.tags);
        if (moods.isEmpty()) moods.addAll(fallback.moods);
        if (comicCharacters.isEmpty()) comicCharacters.addAll(fallback.comicCharacters);
        if (comicTeams.isEmpty()) comicTeams.addAll(fallback.comicTeams);
        if (comicLocations.isEmpty()) comicLocations.addAll(fallback.comicLocations);
        if (!explicit) explicit = fallback.explicit;
        if (!abridged) abridged = fallback.abridged;
        if (ageRating == null) ageRating = fallback.ageRating;
        if (contentRating == null) contentRating = fallback.contentRating;
        if (!fixedLayout) fixedLayout = fallback.fixedLayout;
        if (durationSeconds == null) durationSeconds = fallback.durationSeconds;
        if (bitrate == null) bitrate = fallback.bitrate;
        if (sampleRate == null) sampleRate = fallback.sampleRate;
        if (channels == null) channels = fallback.channels;
        if (codec == null) codec = fallback.codec;
        if (chapterCount == 0 && fallback.chapterCount > 0) {
            chapterCount = fallback.chapterCount;
            chaptersJson = fallback.chaptersJson;
        }
        if ("[]".equals(audioTracksJson) && !"[]".equals(fallback.audioTracksJson)) {
            audioTracksJson = fallback.audioTracksJson;
        }
        if (comicInfo == null) comicInfo = fallback.comicInfo;
        if (coverBytes == null) {
            coverBytes = fallback.coverBytes;
            coverSlot = fallback.coverSlot;
        }
    }

    public Map<String, Object> toSummaryMap() {
        Map<String, Object> map = new LinkedHashMap<>();
        if (title != null) map.put("title", title);
        if (subtitle != null) map.put("subtitle", subtitle);
        if (description != null) map.put("description", description);
        if (!authors.isEmpty()) map.put("authors", new ArrayList<>(authors));
        if (!narrators.isEmpty()) map.put("narrators", new ArrayList<>(narrators));
        if (publisher != null) map.put("publisher", publisher);
        if (publishedDate != null) map.put("publishedDate", publishedDate);
        if (publishedYear != null) map.put("publishedYear", publishedYear);
        if (language != null) map.put("language", language);
        if (pageCount != null) map.put("pageCount", pageCount);
        if (isbn10 != null) map.put("isbn10", isbn10);
        if (isbn13 != null) map.put("isbn13", isbn13);
        if (asin != null) map.put("asin", asin);
        if (seriesName != null) map.put("seriesName", seriesName);
        if (seriesPositionStr != null) map.put("seriesPosition", seriesPositionStr);
        if (!categories.isEmpty()) map.put("categories", new ArrayList<>(categories));
        if (!tags.isEmpty()) map.put("tags", new ArrayList<>(tags));
        return map;
    }

    public static void addIdentifier(ExtractedMetadata meta, String raw) {
        if (raw == null || raw.isBlank()) return;
        String clean = raw.replaceAll("[^0-9A-Za-z]", "").toUpperCase();
        if (clean.matches("^97[89]\\d{10}$")) {
            meta.setIsbn13(clean);
        } else if (clean.matches("^\\d{9}[0-9X]$")) {
            meta.setIsbn10(clean);
        } else if (clean.matches("^B0[0-9A-Z]{8}$")) {
            meta.setAsin(clean);
        }
    }

    public static List<String> splitCommaValues(String raw) {
        if (raw == null || raw.isBlank()) return List.of();
        List<String> out = new ArrayList<>();
        for (String part : raw.split("[,;]")) {
            String t = part.trim();
            if (!t.isEmpty()) out.add(t);
        }
        return out;
    }

    private static String clean(String v) {
        if (v == null) return null;
        String t = v.trim();
        return t.isEmpty() ? null : t;
    }

    private static void addClean(Set<String> target, String value) {
        String c = clean(value);
        if (c != null) target.add(c);
    }
}
