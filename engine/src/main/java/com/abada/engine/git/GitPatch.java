package com.abada.engine.git;

import com.abada.engine.project.ProjectArchiveService;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import org.eclipse.jgit.diff.DiffAlgorithm;
import org.eclipse.jgit.diff.DiffFormatter;
import org.eclipse.jgit.diff.RawText;
import org.eclipse.jgit.diff.RawTextComparator;
import org.eclipse.jgit.util.QuotedString;

/** The change of one project file as a patch {@code git apply} accepts. */
public final class GitPatch {
    private GitPatch() {}

    public static byte[] of(String path, String before, String after) {
        RawText from = text(before);
        RawText to = text(after);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        String oldName = QuotedString.GIT_PATH.quote("a/" + path);
        String newName = QuotedString.GIT_PATH.quote("b/" + path);
        try (DiffFormatter formatter = new DiffFormatter(out)) {
            out.write(("diff --git " + oldName + " " + newName + "\n--- " + oldName + "\n+++ " + newName + "\n")
                    .getBytes(StandardCharsets.UTF_8));
            formatter.format(DiffAlgorithm.getAlgorithm(DiffAlgorithm.SupportedAlgorithm.HISTOGRAM)
                    .diff(RawTextComparator.DEFAULT, from, to), from, to);
            formatter.flush();
        } catch (IOException exception) {
            throw new UncheckedIOException(exception);
        }
        return out.toByteArray();
    }

    /** The file as the project folder holds it: the source with one final newline. */
    private static RawText text(String source) {
        return new RawText(ProjectArchiveService.normalizeSource(source).getBytes(StandardCharsets.UTF_8));
    }
}
