package com.automatedcodereviewtool.dto.request;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;

/**
 * Request body for {@code POST /api/repos/connect}.
 *
 * <p>The repository is identified by its full GitHub name
 * ({@code owner/repo}) — we resolve it to a numeric ID via
 * {@code GitHubService} so we can later install the webhook
 * and persist encrypted secrets under that ID. The pattern follows
 * GitHub's naming rules (owner: letters, digits, hyphens; name: also
 * {@code .} and {@code _}, never {@code .} or {@code ..}) and matches the
 * check in {@code GitHubService.RepoPath}, so every accepted name is a
 * valid GitHub path.</p>
 */
public record ConnectRepoRequest(
        @NotBlank
        @Pattern(regexp = "^[A-Za-z0-9-]+/(?!\\.{1,2}$)[A-Za-z0-9._-]+$",
                message = "must be in 'owner/repo' format")
        String fullName
) {
}
