package eu.pajonti.yolk.catalog.customfields;

import eu.pajonti.yolk.security.AuthContext;
import eu.pajonti.yolk.security.YolkPrincipal;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/api/v1")
@Tag(name = "Custom Fields", description = "Typed custom fields (TEXT, INT, FLOAT, BOOL, RATING, ENUM, DATE, MULTI_TEXT) for works, Magic Shelves & restrictions")
public class CustomFieldController {

    private final CustomFieldService service;

    public CustomFieldController(CustomFieldService service) {
        this.service = service;
    }

    @GetMapping("/custom-fields")
    @Operation(summary = "List all custom field schema definitions")
    public List<CustomFieldService.CustomFieldDefView> listDefs() {
        AuthContext.requireAuthenticated();
        return service.listDefs();
    }

    @PostMapping("/custom-fields")
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary = "Create a new typed custom field definition")
    public CustomFieldService.CustomFieldDefView createDef(
            @RequestBody CustomFieldService.UpsertFieldDefRequest req,
            HttpServletRequest http
    ) {
        YolkPrincipal principal = AuthContext.requireAuthenticated();
        return service.createDef(principal, req, http.getRemoteAddr(), http.getHeader("User-Agent"));
    }

    @PatchMapping("/custom-fields/{id}")
    @Operation(summary = "Update a custom field definition")
    public CustomFieldService.CustomFieldDefView updateDef(
            @PathVariable String id,
            @RequestBody CustomFieldService.UpsertFieldDefRequest req,
            HttpServletRequest http
    ) {
        YolkPrincipal principal = AuthContext.requireAuthenticated();
        return service.updateDef(principal, id, req, http.getRemoteAddr(), http.getHeader("User-Agent"));
    }

    @DeleteMapping("/custom-fields/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(summary = "Delete a custom field definition and its values")
    public void deleteDef(@PathVariable String id, HttpServletRequest http) {
        YolkPrincipal principal = AuthContext.requireAuthenticated();
        service.deleteDef(principal, id, http.getRemoteAddr(), http.getHeader("User-Agent"));
    }

    @GetMapping("/works/{workId}/custom-fields")
    @Operation(summary = "Get all custom field values for a work")
    public List<CustomFieldService.WorkCustomValueView> getWorkValues(@PathVariable String workId) {
        AuthContext.requireAuthenticated();
        return service.getWorkValues(workId);
    }

    @PutMapping("/works/{workId}/custom-fields")
    @Operation(summary = "Set or clear custom field values for a work")
    public List<CustomFieldService.WorkCustomValueView> setWorkValues(
            @PathVariable String workId,
            @RequestBody List<CustomFieldService.SetWorkCustomValueInput> inputs,
            HttpServletRequest http
    ) {
        YolkPrincipal principal = AuthContext.requireAuthenticated();
        return service.setWorkValues(principal, workId, inputs, http.getRemoteAddr(), http.getHeader("User-Agent"));
    }
}
