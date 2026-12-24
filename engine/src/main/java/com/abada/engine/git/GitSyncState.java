package com.abada.engine.git;

import com.abada.engine.project.ProjectArchiveService;
import com.abada.engine.project.ProjectArchiveService.ProjectState;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.SortedMap;
import java.util.SortedSet;
import java.util.TreeMap;
import java.util.TreeSet;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.ObjectInserter;

/**
 * What the branch and the project held after their last synchronization (G4), file by file. Comparing each side
 * with it says who changed a file, without the history of the repository.
 */
record GitSyncState(SortedMap<String, Side> files, SortedSet<String> folders) {
    private static final ObjectMapper JSON = new ObjectMapper();

    /** {@code git} is the blob id in the branch, {@code studio} the fingerprint in the project; null when absent. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Side(String git, String studio) {}

    /** A file changed on both sides; {@code git} is the branch's blob id, null when the branch deleted it. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Conflict(String path, String git) {}

    static GitSyncState empty() {
        return new GitSyncState(new TreeMap<>(), new TreeSet<>());
    }

    static GitSyncState parse(String json) {
        if (json == null) return empty();
        try {
            return JSON.readValue(json, GitSyncState.class);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("The stored Git synchronization state cannot be read", exception);
        }
    }

    static List<Conflict> conflicts(String json) {
        if (json == null) return List.of();
        try {
            return JSON.readValue(json, new TypeReference<List<Conflict>>() {});
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("The stored Git conflicts cannot be read", exception);
        }
    }

    static String write(Object value) {
        try {
            return JSON.writeValueAsString(value);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException(exception);
        }
    }

    Side side(String path) {
        return files.getOrDefault(path, new Side(null, null));
    }

    boolean changedInStudio(String path, ProjectState now) {
        return !Objects.equals(side(path).studio(), now.fingerprints().get(path));
    }

    boolean changedInGit(String path, Map<String, byte[]> branch) {
        return !Objects.equals(side(path).git(), blobId(branch.get(path)));
    }

    /** Every file known to one side or to the state, without the manifest, which is derived. */
    SortedSet<String> paths(ProjectState now, Map<String, byte[]> branch) {
        SortedSet<String> paths = new TreeSet<>(files.keySet());
        paths.addAll(now.fingerprints().keySet());
        paths.addAll(branch.keySet());
        paths.remove(ProjectArchiveService.MANIFEST);
        return paths;
    }

    /** Same content; a process is compared as it is exported, with one final newline. */
    static boolean same(String path, byte[] left, byte[] right) {
        if (left == null || right == null) return left == right;
        if (Arrays.equals(left, right)) return true;
        String lower = path.toLowerCase(Locale.ROOT);
        if (!lower.endsWith(".apl.yaml") && !lower.endsWith(".apl.yml")) return false;
        return ProjectArchiveService.normalizeSource(new String(left, StandardCharsets.UTF_8))
                .equals(ProjectArchiveService.normalizeSource(new String(right, StandardCharsets.UTF_8)));
    }

    /** The id Git gives this content; null for a file that does not exist. */
    static String blobId(byte[] content) {
        if (content == null) return null;
        try (ObjectInserter.Formatter formatter = new ObjectInserter.Formatter()) {
            return formatter.idFor(Constants.OBJ_BLOB, content).name();
        }
    }
}
