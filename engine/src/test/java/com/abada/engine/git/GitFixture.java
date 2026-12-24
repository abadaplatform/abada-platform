package com.abada.engine.git;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.PersonIdent;

/** A small working copy whose commits the tests make the engine follow. */
final class GitFixture implements AutoCloseable {
    static final String BRANCH = "main";
    final Path directory;
    final Git git;

    GitFixture(Path directory) throws Exception {
        this.directory = directory;
        this.git = Git.init().setDirectory(directory.toFile()).setInitialBranch(BRANCH).call();
    }

    String url() {
        return directory.toUri().toString().replaceFirst("^file:/+", "file:///");
    }

    /** Writes the files (null deletes one) and commits; returns the commit's SHA. */
    String commit(String message, Map<String, String> files) throws Exception {
        for (Map.Entry<String, String> file : files.entrySet()) {
            Path path = directory.resolve(file.getKey());
            if (file.getValue() == null) {
                Files.delete(path);
                continue;
            }
            Files.createDirectories(path.getParent());
            Files.writeString(path, file.getValue());
        }
        git.add().addFilepattern(".").call();
        git.add().addFilepattern(".").setUpdate(true).call();
        PersonIdent dev = new PersonIdent("Dev", "dev@example.com");
        return git.commit().setMessage(message).setAuthor(dev).setCommitter(dev).setSign(false).call().getName();
    }

    /** Takes into the working copy what the engine pushed to the branch, and returns the commit. */
    org.eclipse.jgit.revwalk.RevCommit pull() throws Exception {
        git.reset().setMode(org.eclipse.jgit.api.ResetCommand.ResetType.HARD).setRef("refs/heads/" + BRANCH).call();
        return git.log().setMaxCount(1).call().iterator().next();
    }

    String read(String path) throws IOException {
        return Files.readString(directory.resolve(path));
    }

    boolean holds(String path) {
        return Files.exists(directory.resolve(path));
    }

    static String apl(String key, String topic) {
        return """
                version: abada.io/v1
                metadata:
                  key: %s
                  name: %s
                flow:
                  entry: start
                  nodes:
                    - id: start
                      type: webhook
                      next: work
                    - id: work
                      type: engine-task
                      service: %s
                      next: end
                    - id: end
                      type: end
                """.formatted(key, key, topic);
    }

    static String resource(String name) {
        try (InputStream stream = GitFixture.class.getClassLoader().getResourceAsStream(name)) {
            return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException exception) {
            throw new UncheckedIOException(exception);
        }
    }

    @Override
    public void close() {
        git.close();
    }
}
