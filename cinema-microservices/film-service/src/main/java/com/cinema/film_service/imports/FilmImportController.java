package com.cinema.film_service.imports;

import com.cinema.Enum.SuccessMessage;
import com.cinema.controller.BaseController;
import com.cinema.dto.response.APIResponse;
import com.cinema.dto.response.ActionMessageResponse;
import com.cinema.exception.BusinessException;
import com.cinema.exception.ErrorCode;
import com.cinema.film_service.dto.request.CreateFilmRequest;
import com.cinema.film_service.services.FilmService;
import com.cinema.http.RequestAuthUtils;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import java.util.List;
import java.util.Arrays;
import java.util.Locale;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.http.ResponseEntity;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class FilmImportController extends BaseController {
    private static final int PAGE_SIZE = 10;
    private static final List<SourceOption> SOURCES = Arrays.stream(FilmImportSource.values())
            .map(source -> new SourceOption(source.name(), source.getLabel())).toList();
    private final ImportedFilmRepository drafts;
    private final FilmService films;
    private final FilmImportJobs jobs;
    private final FilmImportCatalog catalog;
    private final ThreadPoolTaskScheduler scheduler;

    FilmImportController(ImportedFilmRepository drafts, FilmService films, FilmImportJobs jobs, FilmImportCatalog catalog,
                         @Qualifier("filmImportScheduler") ThreadPoolTaskScheduler scheduler) {
        this.drafts = drafts;
        this.films = films;
        this.jobs = jobs;
        this.catalog = catalog;
        this.scheduler = scheduler;
    }

    @GetMapping("/api/films/import-drafts")
    public ResponseEntity<APIResponse<DraftPage>> list(
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "") String keyword,
            @RequestParam(defaultValue = "") String source, HttpServletRequest request) {
        RequestAuthUtils.requireAnyRole(request, "ADMIN");
        var result = drafts.searchPending(keyword.strip().toLowerCase(Locale.ROOT), source, PageRequest.of(Math.max(0, page), PAGE_SIZE,
                Sort.by(Sort.Order.desc("importedAt"), Sort.Order.desc("id"))));
        return ok(SuccessMessage.FILMS_SEARCHED, new DraftPage(result.getContent(), result.hasNext(),
                result.getTotalElements(), result.getTotalPages(), jobs.manualRun(), SOURCES));
    }

    @PostMapping("/api/films/import-drafts/run")
    public ResponseEntity<APIResponse<FilmImportJobs.ManualRun>> runNow(HttpServletRequest request) {
        RequestAuthUtils.requireAnyRole(request, "ADMIN");
        jobs.requestManualRun(scheduler);
        return ResponseEntity.accepted().body(ok(SuccessMessage.FILMS_SEARCHED, jobs.manualRun()).getBody());
    }

    @PostMapping("/api/films/import-drafts/{id}/approve")
    @Transactional
    public ResponseEntity<APIResponse<ActionMessageResponse>> approve(@PathVariable UUID id,
            @Valid @RequestBody CreateFilmRequest film, HttpServletRequest request) {
        RequestAuthUtils.requireAnyRole(request, "ADMIN");
        ImportedFilm draft = requirePendingDraft(id);
        catalog.resolveMissingSelections(draft, film);
        var result = films.createFilm(film, request);
        draft.markReviewed();
        return created(SuccessMessage.FILM_CREATED, result);
    }

    @PostMapping("/api/films/import-drafts/{id}/dismiss")
    @Transactional
    public ResponseEntity<APIResponse<Void>> dismiss(@PathVariable UUID id, HttpServletRequest request) {
        RequestAuthUtils.requireAnyRole(request, "ADMIN");
        requirePendingDraft(id).markReviewed();
        return ok(SuccessMessage.FILM_UPDATED, (Void) null);
    }

    @PostMapping("/api/films/import-drafts/{id}/prepare")
    @Transactional
    public ResponseEntity<APIResponse<FilmImportCatalog.PreparedCatalog>> prepare(@PathVariable UUID id,
            HttpServletRequest request) {
        RequestAuthUtils.requireAnyRole(request, "ADMIN");
        return ok(SuccessMessage.FILMS_SEARCHED, catalog.prepare(requirePendingDraft(id)));
    }

    private ImportedFilm requirePendingDraft(UUID id) {
        return drafts.findByIdAndReviewedAtIsNull(id)
                .orElseThrow(() -> new BusinessException(ErrorCode.FILM_NOT_FOUND));
    }

    public record DraftPage(List<ImportedFilm> items, boolean hasNext, long totalElements, int totalPages,
                            FilmImportJobs.ManualRun manualRun, List<SourceOption> sources) {}

    public record SourceOption(String value, String label) {}
}
