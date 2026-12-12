package com.cinema.film_service.imports;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

@Configuration
class FilmImportScheduling {
    @Bean(defaultCandidate = false)
    ThreadPoolTaskScheduler filmImportScheduler() {
        var scheduler = new ThreadPoolTaskScheduler();
        scheduler.setThreadNamePrefix("film-import-");
        return scheduler;
    }
}
