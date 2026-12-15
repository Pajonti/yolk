package eu.pajonti.yolk.metadata;

import java.util.List;

public interface MetadataProvider {
    String id();
    String displayName();
    boolean supportsMediaType(String mediaType);
    List<MetadataCandidate> search(MetadataQuery query);
}
