package com.abada.engine.api;

import com.abada.engine.git.GitLinkService;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.Objects;
import java.util.stream.Stream;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Push notifications of a linked repository (G3). No Abada identity: the call
 * proves it knows the link's secret, signed (GitHub, Gitea, Forgejo) or sent as
 * is (GitLab). It can only make the engine look at the branch sooner.
 */
@RestController
@RequestMapping("/v1/git-webhooks")
public class GitWebhookController {
    private final GitLinkService links;

    public GitWebhookController(GitLinkService links) {
        this.links = links;
    }

    @PostMapping("/{webhookId}")
    public ResponseEntity<Void> push(@PathVariable String webhookId,
            @RequestHeader(value = "X-Hub-Signature-256", required = false) String github,
            @RequestHeader(value = "X-Gitea-Signature", required = false) String gitea,
            @RequestHeader(value = "X-Forgejo-Signature", required = false) String forgejo,
            @RequestHeader(value = "X-Gitlab-Token", required = false) String gitlab,
            HttpServletRequest request) throws IOException {
        var signatures = Stream.of(github, gitea, forgejo).filter(Objects::nonNull).toList();
        if (!links.webhook(webhookId, signatures, gitlab, request.getInputStream())) {
            // The same answer for an unknown link and a wrong secret.
            throw new ApiException(HttpStatus.UNAUTHORIZED, ApiErrorCode.AUTHENTICATION_REQUIRED,
                    "The webhook secret does not match");
        }
        return ResponseEntity.accepted().build();
    }
}
