package com.automatedcodereviewtool;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.data.web.config.EnableSpringDataWebSupport;
import org.springframework.scheduling.annotation.EnableScheduling;

import static org.springframework.data.web.config.EnableSpringDataWebSupport.PageSerializationMode.VIA_DTO;

/**
 * automated-code-review-tool API gateway entry point.
 *
 * Hosts the OAuth flow, webhook handlers, and proxies review requests
 * to the ml-worker service. Paged responses use Spring Data's stable DTO
 * shape ({@code {"content": [...], "page": {"size", "number",
 * "totalElements", "totalPages"}}}), not the internal {@code PageImpl}.
 */
@SpringBootApplication
@EnableScheduling
@EnableSpringDataWebSupport(pageSerializationMode = VIA_DTO)
public class AutomatedCodeReviewToolApplication {

    public static void main(String[] args) {
        SpringApplication.run(AutomatedCodeReviewToolApplication.class, args);
    }
}
