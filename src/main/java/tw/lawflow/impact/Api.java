package tw.lawflow.impact;

import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.io.IOException;
import java.security.Principal;
import java.time.LocalDate;
import java.util.*;
import org.springframework.http.*;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import tw.lawflow.config.Audit;
import tw.lawflow.law.LawService;
import tw.lawflow.rule.*;

@RestController
@RequestMapping("/api")
class Api {
    record Start(@NotNull UUID amendmentId, @NotNull UUID rulebookId) {}
    record Decision(@NotNull Boolean accept, @Size(max = 5000) String text, String articleNo, @Size(max = 500) String reason) {}
    record DateConfirm(@NotNull LocalDate on, @NotBlank @Size(max = 300) String basis) {}

    private final LawService laws;
    private final RulebookService rulebooks;
    private final AssessmentService service;
    private final Audit audit;

    Api(LawService laws, RulebookService rulebooks, AssessmentService service, Audit audit) {
        this.laws = laws;
        this.rulebooks = rulebooks;
        this.service = service;
        this.audit = audit;
    }

    @GetMapping("/me")
    Map<String, Object> me(Authentication a) { return Map.of("name", a.getName(), "roles", a.getAuthorities().stream().map(x -> x.getAuthority()).filter(x -> x.startsWith("ROLE_")).map(x -> x.substring(5)).toList()); }

    @PostMapping("/laws") LawService.Imported law(@RequestParam MultipartFile file, Principal p) throws IOException { return laws.importLaw(file.getBytes(), p.getName()); }
    @GetMapping("/amendments") List<Map<String, Object>> amendments() { return laws.amendments(); }
    @GetMapping("/amendments/{id}") List<LawService.ChangeView> changes(@PathVariable UUID id) { return laws.changes(id); }

    @PostMapping("/amendments/{id}/articles/{no}/effective-date") @ResponseStatus(HttpStatus.NO_CONTENT)
    void confirm(@PathVariable UUID id, @PathVariable String no, @RequestBody @Valid DateConfirm d, Principal p) { laws.confirmEffective(id, no, d.on(), d.basis(), p.getName()); }

    @PostMapping("/rulebooks") @ResponseStatus(HttpStatus.CREATED)
    RulebookService.Version rulebook(@RequestParam @NotBlank String name, @RequestParam LocalDate effectiveOn, @RequestParam MultipartFile file, Principal p) throws IOException {
        return rulebooks.create(name.strip(), file.getBytes(), effectiveOn, p.getName());
    }
    @GetMapping("/rulebooks") List<Map<String, Object>> rulebooks() { return rulebooks.list(); }
    @GetMapping("/rulebooks/{id}") List<RuleArticle> rulebook(@PathVariable UUID id) { return rulebooks.articles(rulebooks.latest(id).id()); }

    @PostMapping("/assessments") @ResponseStatus(HttpStatus.ACCEPTED)
    Map<String, Object> start(@RequestBody @Valid Start s, Principal p) { return Map.of("id", service.start(s.amendmentId(), s.rulebookId(), p.getName())); }
    @GetMapping("/assessments") List<Map<String, Object>> assessments() { return service.list(); }
    @GetMapping("/assessments/{id}") AssessmentService.View assessment(@PathVariable UUID id) { return service.view(id); }
    @GetMapping("/assessments/{id}/audit") List<Map<String, Object>> audit(@PathVariable UUID id) { return audit.of(id); }

    @PostMapping("/assessments/{id}/items/{item}")
    AssessmentService.View decide(@PathVariable UUID id, @PathVariable long item, @RequestBody @Valid Decision d, Principal p) {
        return service.decide(id, item, d.accept(), d.text(), d.articleNo(), d.reason(), p.getName());
    }
    @PostMapping("/assessments/{id}/publish") AssessmentService.View publish(@PathVariable UUID id, Principal p) { return service.publish(id, p.getName()); }
    @PostMapping("/assessments/{id}/cancel") @ResponseStatus(HttpStatus.NO_CONTENT) void cancel(@PathVariable UUID id, Principal p) { service.cancel(id, p.getName()); }

    @GetMapping("/assessments/{id}/comparison.docx")
    ResponseEntity<byte[]> comparison(@PathVariable UUID id) throws IOException {
        return ResponseEntity.ok().contentType(MediaType.parseMediaType("application/vnd.openxmlformats-officedocument.wordprocessingml.document"))
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"comparison.docx\"").body(ComparisonExport.docx(service.view(id)));
    }
}
