package com.cinema.film_service.imports;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.cinema.film_service.repository.FilmRepository;
import com.cinema.film_service.dto.request.CreateFilmRequest;
import com.cinema.film_service.entity.Actor;
import com.cinema.film_service.entity.FilmType;
import com.cinema.film_service.repository.ActorRepository;
import com.cinema.film_service.repository.FilmTypeRepository;
import com.cinema.film_service.services.FilmService;
import com.cinema.exception.BusinessException;
import com.cinema.http.HeaderNames;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.jsoup.Jsoup;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Page;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;

class FilmImportJobsTest {
    @Test
    void preparingTwiceReusesCatalogEntriesAndTracksThemUntilReview() {
        var actors = mock(ActorRepository.class);
        var types = mock(FilmTypeRepository.class);
        var catalog = new FilmImportCatalog(actors, types, mock(JdbcTemplate.class));
        var oldActor = UUID.randomUUID();
        var newActor = UUID.randomUUID();
        var oldType = UUID.randomUUID();
        var newType = UUID.randomUUID();
        var preparedActor = Actor.builder().id(newActor).name("Diễn viên B").importPrepared(true).build();
        var preparedType = FilmType.builder().id(newType).name("Phiêu lưu").importPrepared(true).build();
        when(actors.findAllByNameIgnoreCaseAndIsDeletedFalse("Diễn viên A"))
                .thenReturn(List.of(Actor.builder().id(oldActor).name("Diễn viên A").build()));
        when(actors.findAllByNameIgnoreCaseAndIsDeletedFalse("Diễn viên B"))
                .thenReturn(List.of(), List.of(preparedActor));
        when(actors.save(any(Actor.class))).thenAnswer(call -> {
            Actor actor = call.getArgument(0);
            assertEquals("Diễn viên B", actor.getName());
            assertEquals(Boolean.TRUE, actor.getImportPrepared());
            return preparedActor;
        });
        when(types.findByNameIgnoreCaseAndIsDeletedFalse("Hành động"))
                .thenReturn(Optional.of(FilmType.builder().id(oldType).name("Hành động").build()));
        when(types.findByNameIgnoreCaseAndIsDeletedFalse("Phiêu lưu"))
                .thenReturn(Optional.empty(), Optional.of(preparedType));
        when(types.save(any(FilmType.class))).thenAnswer(call -> {
            FilmType type = call.getArgument(0);
            assertEquals("Phiêu lưu", type.getName());
            assertEquals(Boolean.TRUE, type.getImportPrepared());
            return preparedType;
        });
        var draft = new ImportedFilm("CINESTAR", "https://example.test/movie", "phim mau", "Phim mẫu",
                "Đạo diễn A", "Diễn viên A; Diễn viên B, diễn viên b", "Hành động, Phiêu lưu",
                "100 phút", "Việt Nam", "Tiếng Việt", "T13", "12/12/2026", "Nội dung", "", "");
        var prepared = catalog.prepare(draft);
        assertEquals(List.of(oldActor, newActor), prepared.actors().stream().map(FilmImportCatalog.CatalogOption::id).toList());
        assertEquals(List.of(oldType, newType), prepared.types().stream().map(FilmImportCatalog.CatalogOption::id).toList());
        assertEquals(prepared, catalog.prepare(draft));
        verify(actors).save(any(Actor.class));
        verify(types).save(any(FilmType.class));
        assertEquals(2, draft.getPreparedActorIds().size());
        assertEquals(2, draft.getPreparedTypeIds().size());
        draft.markReviewed();
        assertEquals(0, draft.getPreparedActorIds().size());
        assertEquals(0, draft.getPreparedTypeIds().size());
    }

    @Test
    void onlySystemAdminCanListApproveOrDismissDrafts() {
        var drafts = mock(ImportedFilmRepository.class);
        var films = mock(FilmService.class);
        var jobs = mock(FilmImportJobs.class);
        var controller = new FilmImportController(drafts, films, jobs, null, null);
        var draftId = UUID.randomUUID();
        for (String role : List.of("MANAGER", "STAFF", "CUSTOMER", "")) {
            var request = new MockHttpServletRequest();
            if (!role.isEmpty()) request.addHeader(HeaderNames.X_USER_ROLE, role);
            assertThrows(BusinessException.class, () -> controller.list(0, "", "", request));
            assertThrows(BusinessException.class, () -> controller.approve(draftId, new CreateFilmRequest(), request));
            assertThrows(BusinessException.class, () -> controller.prepare(draftId, request));
            assertThrows(BusinessException.class, () -> controller.dismiss(draftId, request));
            assertThrows(BusinessException.class, () -> controller.runNow(request));
        }
        verifyNoInteractions(drafts, films, jobs);
        when(drafts.searchPending(any(), any(), any())).thenReturn(Page.empty());
        var admin = new MockHttpServletRequest();
        admin.addHeader(HeaderNames.X_USER_ROLE, "ADMIN");
        assertEquals(200, controller.list(0, "", "", admin).getStatusCode().value());
    }

    @Test
    void repeatedCinestarRunAndDuplicateCgvListingDoNotFetchDetailsAgain() {
        var drafts = mock(ImportedFilmRepository.class);
        var duplicates = mock(DuplicateFilmSourceRepository.class);
        var films = mock(FilmRepository.class);
        var saved = new ArrayList<ImportedFilm>();
        when(drafts.findByTitleKey(any(String.class))).thenAnswer(call -> saved.stream()
                .filter(film -> film.getTitleKey().equals(call.getArgument(0))).toList());
        when(drafts.findSourceUrls()).thenAnswer(call -> saved.stream().map(ImportedFilm::getSourceUrl).toList());
        when(drafts.saveAndFlush(any(ImportedFilm.class))).thenAnswer(call -> {
            ImportedFilm draft = call.getArgument(0);
            saved.add(draft);
            return draft;
        });
        var jobs = new FilmImportJobs(drafts, duplicates, films, 10);
        var detailRequests = new AtomicInteger();

        String cinestarList = IntStream.rangeClosed(1, 10)
                .mapToObj(id -> """
                        <div class="web-movie-box"><div class="info">
                        <a class="name" href="/movie/00000000-0000-4000-8000-%012d/">Phim mẫu %d (T13)</a>
                        </div></div>
                        """.formatted(id, id))
                .collect(Collectors.joining());
        FilmImportSource.PageLoader cinestar = url -> {
            if (url.endsWith("/showing/") || url.endsWith("/upcoming/")) return Jsoup.parse(cinestarList, url);
            detailRequests.incrementAndGet();
            int film = Integer.parseInt(url.substring(url.length() - 13, url.length() - 1));
            return Jsoup.parse("""
                    <h1 class="heading">Phim mẫu %d (T13)</h1>
                    <img fetchpriority="high" alt="Phim mẫu" src="https://cinestar.com.vn/poster.jpg">
                    <ul class="info-detail">
                      <li class="txt">Hành động</li><li class="txt">100 phút</li>
                      <li class="txt">Việt Nam</li><li class="txt">Tiếng Việt</li><li class="txt">T13</li>
                    </ul>
                    <div class="detail-ct-bd">
                      <ul><li>: Đạo diễn A</li><li>: Diễn viên A, Diễn viên B</li><li>: 12/12/2026</li></ul>
                      <div class="ct"><div class="dt"><p class="txt line-clamp-6">Nội dung phim</p></div></div>
                    </div>
                    <script>self.__next_f.push([1,"{\\"trailer\\":\\"coWEim83YmQ\\"}"])</script>
                    """.formatted(film), url);
        };

        jobs.run(FilmImportSource.CINESTAR, cinestar);
        jobs.run(FilmImportSource.CINESTAR, cinestar);
        assertEquals(10, saved.size());
        assertEquals(10, detailRequests.get());
        assertEquals("https://cinestar.com.vn/poster.jpg", saved.get(0).getPosterUrl());
        assertEquals("https://www.youtube-nocookie.com/embed/coWEim83YmQ", saved.get(0).getTrailerUrl());

        FilmImportSource.PageLoader cgv = url -> {
            if (url.contains("/movies/")) return Jsoup.parse("""
                    <div class="film-lists"><h2 class="product-name"><a href="/default/exists.html">PHIM MAU 1</a></h2></div>
                    <div class="film-lists"><h2 class="product-name"><a href="/default/remake.html">Phim mẫu 1</a></h2></div>
                    <div class="film-lists"><h2 class="product-name"><a href="/default/incomplete.html">Phim thiếu</a></h2></div>
                    """, url);
            detailRequests.incrementAndGet();
            String cast = url.endsWith("/exists.html") ? "Dien vien A, Dien vien B" : "Diễn viên C, Diễn viên D";
            String title = url.endsWith("/incomplete.html") ? "Phim thiếu" : "Phim mẫu 1";
            String trailer = url.endsWith("/incomplete.html") ? ""
                    : "<div class='product_view_trailer'><iframe src='//www.youtube.com/embed/XBKp2AWzqNY'></iframe></div>";
            return Jsoup.parse("""
                    <div class="product-name-reponsive"><h1>%s</h1></div>
                    <img id="image-main" src="https://www.cgv.vn/poster.jpg">
                    <section class="product-essential">
                      <div><label>Đạo diễn</label><div class="std">Đạo diễn A</div></div>
                      <div><label>Diễn viên</label><div class="std">%s</div></div>
                      <div><label>Thể loại</label><div class="std">Hành động</div></div>
                      <div><label>Thời lượng</label><div class="std">100 phút</div></div>
                      <div><label>Quốc gia</label><div class="std">Việt Nam</div></div>
                      <div><label>Ngôn ngữ</label><div class="std">Tiếng Việt</div></div>
                      <div><label>Khởi chiếu</label><div class="std">12/12/2026</div></div>
                      <div><label>Rated</label><div class="std">T13</div></div>
                    </section>
                    <div id="collateral-tabs"><div class="tab-content"><div class="std">Nội dung phim</div></div></div>
                    %s
                    """.formatted(title, cast, trailer), url);
        };
        jobs.run(FilmImportSource.CGV, cgv);
        verify(duplicates).save(any(DuplicateFilmSource.class));
        assertEquals(13, detailRequests.get());
        assertEquals(11, saved.size());
        assertEquals(Boolean.TRUE, saved.get(10).getPossibleDuplicate());
        assertEquals("https://www.youtube-nocookie.com/embed/XBKp2AWzqNY", saved.get(10).getTrailerUrl());
        when(duplicates.findSourceUrls()).thenReturn(List.of("https://www.cgv.vn/default/exists.html"));
        jobs.run(FilmImportSource.CGV, cgv);
        assertEquals(14, detailRequests.get());
        assertEquals(11, saved.size());
    }
}
