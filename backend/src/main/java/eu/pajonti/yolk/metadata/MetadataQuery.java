package eu.pajonti.yolk.metadata;

public record MetadataQuery(
        String title,
        String author,
        String isbn,
        String asin,
        String mediaType,
        String language,
        Double durationSeconds
) {
    public String primarySearchText() {
        if (isbn != null && !isbn.isBlank()) return isbn.trim();
        if (asin != null && !asin.isBlank()) return asin.trim();
        String t = title == null ? "" : title.trim();
        String a = author == null ? "" : author.trim();
        return (t + " " + a).trim();
    }
}
