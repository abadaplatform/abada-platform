package com.abada.engine.api;

import com.abada.engine.git.GitLinkService;
import com.abada.engine.git.GitLinkService.GitLink;
import com.abada.engine.git.GitLinkService.LinkRequest;
import com.abada.engine.git.GitLinkService.ResolveRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** The Git branch a project follows (G3). Without a link nothing changes for the project. */
@RestController
@RequestMapping("/v1/projects/{projectId}/git-link")
public class ProjectGitLinkController {
    private final GitLinkService links;

    public ProjectGitLinkController(GitLinkService links) {
        this.links = links;
    }

    @GetMapping
    public GitLink get(@PathVariable String projectId) {
        return links.get(projectId);
    }

    /** Links or relinks. The answer to the first call is the only one that carries the webhook secret. */
    @PutMapping
    public GitLink link(@PathVariable String projectId, @RequestBody LinkRequest request) {
        return links.link(projectId, request);
    }

    @DeleteMapping
    public ResponseEntity<Void> unlink(@PathVariable String projectId) {
        links.unlink(projectId);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/sync")
    public ResponseEntity<GitLink> sync(@PathVariable String projectId) {
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(links.requestSync(projectId));
    }

    /** For each file changed on both sides, keeps the version of Studio or of the branch (G4). */
    @PostMapping("/resolve")
    public ResponseEntity<GitLink> resolve(@PathVariable String projectId, @RequestBody ResolveRequest request) {
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(links.resolve(projectId, request));
    }

    @PostMapping("/webhook-secret")
    public GitLink rotateWebhookSecret(@PathVariable String projectId) {
        return links.rotateWebhookSecret(projectId);
    }
}
