package eu.pajonti.yolk.playlists;

import eu.pajonti.yolk.security.AuthContext;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/v1/playlists")
@Tag(name = "Audio Playlists", description = "Polymorphic private audio playlists mixing audiobooks and podcast episodes")
public class PlaylistController {

    private final PlaylistService playlistService;

    public PlaylistController(PlaylistService playlistService) {
        this.playlistService = playlistService;
    }

    @GetMapping
    @PreAuthorize("isAuthenticated()")
    @Operation(summary = "List the current user's audio playlists with resolved items")
    public List<PlaylistService.PlaylistView> list(@RequestParam(required = false) String libraryId) {
        return playlistService.listPlaylists(AuthContext.current().orElseThrow(), libraryId);
    }

    @GetMapping("/{id}")
    @PreAuthorize("isAuthenticated()")
    @Operation(summary = "Get a playlist with resolved audiobook & podcast episode queue metadata")
    public PlaylistService.PlaylistView get(@PathVariable String id) {
        return playlistService.getPlaylist(AuthContext.current().orElseThrow(), id);
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("isAuthenticated()")
    @Operation(summary = "Create a new polymorphic audio playlist")
    public PlaylistService.PlaylistView create(@RequestBody PlaylistService.CreatePlaylistRequest req) {
        return playlistService.createPlaylist(AuthContext.current().orElseThrow(), req);
    }

    @PatchMapping("/{id}")
    @PreAuthorize("isAuthenticated()")
    @Operation(summary = "Rename or update description of a playlist")
    public PlaylistService.PlaylistView update(
            @PathVariable String id,
            @RequestBody PlaylistService.UpdatePlaylistRequest req
    ) {
        return playlistService.updatePlaylist(AuthContext.current().orElseThrow(), id, req);
    }

    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @PreAuthorize("isAuthenticated()")
    @Operation(summary = "Delete a playlist")
    public void delete(@PathVariable String id) {
        playlistService.deletePlaylist(AuthContext.current().orElseThrow(), id);
    }

    @PostMapping("/{id}/items")
    @PreAuthorize("isAuthenticated()")
    @Operation(summary = "Batch add audiobooks (WORK) and/or podcast episodes (PODCAST_EPISODE) to a playlist")
    public PlaylistService.PlaylistView addItems(
            @PathVariable String id,
            @RequestBody List<PlaylistService.PlaylistItemRef> items
    ) {
        return playlistService.addItems(AuthContext.current().orElseThrow(), id, items);
    }

    @PostMapping("/{id}/items/remove")
    @PreAuthorize("isAuthenticated()")
    @Operation(summary = "Batch remove items from a playlist")
    public PlaylistService.PlaylistView removeItems(
            @PathVariable String id,
            @RequestBody List<PlaylistService.PlaylistItemRef> items
    ) {
        return playlistService.removeItems(AuthContext.current().orElseThrow(), id, items);
    }

    @PutMapping("/{id}/order")
    @PreAuthorize("isAuthenticated()")
    @Operation(summary = "Manually reorder playlist items")
    public PlaylistService.PlaylistView reorder(
            @PathVariable String id,
            @RequestBody PlaylistService.ReorderRequest req
    ) {
        return playlistService.reorderItems(AuthContext.current().orElseThrow(), id, req.playlistItemIds());
    }

    @PostMapping("/from-shelf/{shelfId}")
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("isAuthenticated()")
    @Operation(summary = "1-click conversion of an audio shelf into a ready-to-play playlist")
    public PlaylistService.PlaylistView createFromShelf(
            @PathVariable String shelfId,
            @RequestBody(required = false) Map<String, String> body
    ) {
        String customName = body != null ? body.get("name") : null;
        return playlistService.createFromShelf(AuthContext.current().orElseThrow(), shelfId, customName);
    }
}
