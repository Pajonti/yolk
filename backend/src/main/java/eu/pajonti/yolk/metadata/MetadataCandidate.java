package eu.pajonti.yolk.metadata;

import java.util.List;
import java.util.Map;

public record MetadataCandidate(
        String provider,
        String externalId,
        double confidence,
        String title,
        String subtitle,
        String description,
        List<String> authors,
        List<String> narrators,
        Map<String, List<String>> comicCreatorsByRole,
        String publisher,
        String publishedDate,
        Integer publishedYear,
        String language,
        Integer pageCount,
        String isbn10,
        String isbn13,
        String asin,
        String seriesName,
        String seriesPosition,
        List<String> categories,
        List<String> tags,
        List<String> moods,
        List<String> comicCharacters,
        List<String> comicTeams,
        List<String> comicLocations,
        Double rating,
        Integer reviewCount,
        String coverUrl,
        Double durationSeconds
) {
    public static Builder builder(String provider, String externalId) {
        return new Builder(provider, externalId);
    }

    public static final class Builder {
        private final String provider;
        private final String externalId;
        private double confidence = 0.75;
        private String title;
        private String subtitle;
        private String description;
        private List<String> authors = List.of();
        private List<String> narrators = List.of();
        private Map<String, List<String>> comicCreatorsByRole = Map.of();
        private String publisher;
        private String publishedDate;
        private Integer publishedYear;
        private String language;
        private Integer pageCount;
        private String isbn10;
        private String isbn13;
        private String asin;
        private String seriesName;
        private String seriesPosition;
        private List<String> categories = List.of();
        private List<String> tags = List.of();
        private List<String> moods = List.of();
        private List<String> comicCharacters = List.of();
        private List<String> comicTeams = List.of();
        private List<String> comicLocations = List.of();
        private Double rating;
        private Integer reviewCount;
        private String coverUrl;
        private Double durationSeconds;

        Builder(String provider, String externalId) {
            this.provider = provider;
            this.externalId = externalId;
        }

        public Builder confidence(double v) { this.confidence = v; return this; }
        public Builder title(String v) { this.title = v; return this; }
        public Builder subtitle(String v) { this.subtitle = v; return this; }
        public Builder description(String v) { this.description = v; return this; }
        public Builder authors(List<String> v) { this.authors = v == null ? List.of() : v; return this; }
        public Builder narrators(List<String> v) { this.narrators = v == null ? List.of() : v; return this; }
        public Builder comicCreatorsByRole(Map<String, List<String>> v) { this.comicCreatorsByRole = v == null ? Map.of() : v; return this; }
        public Builder publisher(String v) { this.publisher = v; return this; }
        public Builder publishedDate(String v) { this.publishedDate = v; return this; }
        public Builder publishedYear(Integer v) { this.publishedYear = v; return this; }
        public Builder language(String v) { this.language = v; return this; }
        public Builder pageCount(Integer v) { this.pageCount = v; return this; }
        public Builder isbn10(String v) { this.isbn10 = v; return this; }
        public Builder isbn13(String v) { this.isbn13 = v; return this; }
        public Builder asin(String v) { this.asin = v; return this; }
        public Builder seriesName(String v) { this.seriesName = v; return this; }
        public Builder seriesPosition(String v) { this.seriesPosition = v; return this; }
        public Builder categories(List<String> v) { this.categories = v == null ? List.of() : v; return this; }
        public Builder tags(List<String> v) { this.tags = v == null ? List.of() : v; return this; }
        public Builder moods(List<String> v) { this.moods = v == null ? List.of() : v; return this; }
        public Builder comicCharacters(List<String> v) { this.comicCharacters = v == null ? List.of() : v; return this; }
        public Builder comicTeams(List<String> v) { this.comicTeams = v == null ? List.of() : v; return this; }
        public Builder comicLocations(List<String> v) { this.comicLocations = v == null ? List.of() : v; return this; }
        public Builder rating(Double v) { this.rating = v; return this; }
        public Builder reviewCount(Integer v) { this.reviewCount = v; return this; }
        public Builder coverUrl(String v) { this.coverUrl = v; return this; }
        public Builder durationSeconds(Double v) { this.durationSeconds = v; return this; }

        public MetadataCandidate build() {
            return new MetadataCandidate(
                    provider, externalId, confidence, title, subtitle, description, authors, narrators,
                    comicCreatorsByRole, publisher, publishedDate, publishedYear, language, pageCount,
                    isbn10, isbn13, asin, seriesName, seriesPosition, categories, tags, moods,
                    comicCharacters, comicTeams, comicLocations, rating, reviewCount, coverUrl, durationSeconds
            );
        }
    }
}
