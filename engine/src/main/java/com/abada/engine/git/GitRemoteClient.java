package com.abada.engine.git;

import com.abada.engine.api.ApiErrorCode;
import com.abada.engine.api.ApiException;
import com.abada.engine.persistence.entity.ProjectGitLinkEntity.AuthType;
import com.abada.engine.project.ProjectTreeService;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.PublicKey;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Stream;
import org.apache.sshd.common.NamedResource;
import org.apache.sshd.common.config.keys.FilePasswordProvider;
import org.apache.sshd.common.config.keys.KeyUtils;
import org.apache.sshd.common.config.keys.PublicKeyEntry;
import org.apache.sshd.common.util.security.SecurityUtils;
import org.eclipse.jgit.api.errors.GitAPIException;
import org.eclipse.jgit.errors.ConfigInvalidException;
import org.eclipse.jgit.internal.storage.file.FileRepository;
import org.eclipse.jgit.dircache.DirCache;
import org.eclipse.jgit.dircache.DirCacheBuilder;
import org.eclipse.jgit.dircache.DirCacheEditor;
import org.eclipse.jgit.dircache.DirCacheEntry;
import org.eclipse.jgit.lib.CommitBuilder;
import org.eclipse.jgit.lib.Config;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.EmptyProgressMonitor;
import org.eclipse.jgit.lib.FileMode;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.ObjectInserter;
import org.eclipse.jgit.lib.ObjectLoader;
import org.eclipse.jgit.lib.PersonIdent;
import org.eclipse.jgit.lib.Ref;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.lib.StoredConfig;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.storage.file.FileBasedConfig;
import org.eclipse.jgit.transport.CredentialsProvider;
import org.eclipse.jgit.transport.FetchConnection;
import org.eclipse.jgit.transport.PushResult;
import org.eclipse.jgit.transport.RefSpec;
import org.eclipse.jgit.transport.RemoteRefUpdate;
import org.eclipse.jgit.transport.SshTransport;
import org.eclipse.jgit.transport.TagOpt;
import org.eclipse.jgit.transport.Transport;
import org.eclipse.jgit.transport.URIish;
import org.eclipse.jgit.transport.UsernamePasswordCredentialsProvider;
import org.eclipse.jgit.transport.sshd.ServerKeyDatabase;
import org.eclipse.jgit.transport.sshd.SshdSessionFactory;
import org.eclipse.jgit.transport.sshd.SshdSessionFactoryBuilder;
import org.eclipse.jgit.treewalk.TreeWalk;
import org.eclipse.jgit.util.FS;
import org.eclipse.jgit.util.SystemReader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/**
 * Reads one branch of a Git repository (G3) and adds commits to it (G4). Only plain Git over HTTPS or SSH
 * is used, so GitHub, GitLab, Gitea and Forgejo, hosted or self-hosted, work
 * the same way. A push is never forced. Always called outside a transaction.
 */
@Component
public class GitRemoteClient {
    private static final Logger log = LoggerFactory.getLogger(GitRemoteClient.class);
    private static final int SOCKET_TIMEOUT_SECONDS = 30;
    /** Reserved by RFC 2606: never a real mailbox. */
    private static final String MAIL_DOMAIN = "abada.invalid";
    private static final String LFS_POINTER = "version https://git-lfs.github.com/spec/";

    static {
        // The engine's result never depends on a gitconfig of the host or the container user.
        SystemReader.setInstance(new IsolatedSystemReader(SystemReader.getInstance()));
    }

    /** What is needed to read a branch. {@code hostKey} is the SSH server key accepted when the project was linked. */
    public record Remote(String repository, String branch, AuthType authType, String username, String secret,
            String hostKey) {
        @Override
        public String toString() {
            return "Remote[" + repository + "#" + branch + ", " + authType + "]";
        }
    }

    /** The commit the branch points at, and the SSH server key that answered (null for HTTPS). */
    public record Head(String commit, String hostKey) {}

    /** The project files of one commit. */
    public record Checkout(String commit, String message, Map<String, byte[]> files, TreeSet<String> folders) {}

    private final GitProperties properties;

    public GitRemoteClient(GitProperties properties) {
        this.properties = properties;
    }

    /** Refuses a URL this installation does not allow, before any connection is made. */
    public void requireAllowed(String repository) {
        URIish uri = parse(repository);
        String scheme = scheme(uri);
        if (!properties.allowsScheme(scheme)) {
            throw invalid("The repository URL must use one of " + properties.allowedSchemes() + ", not " + scheme);
        }
        if (!"file".equals(scheme) && !properties.allowsHost(uri.getHost())) {
            throw invalid("This installation does not allow the Git server " + uri.getHost()
                    + "; an administrator lists the allowed servers in ABADA_GIT_ALLOWED_HOSTS");
        }
    }

    boolean isSsh(String repository) {
        return "ssh".equals(scheme(parse(repository)));
    }

    static String scheme(URIish uri) {
        if (uri.getScheme() != null) return uri.getScheme().toLowerCase(Locale.ROOT);
        return uri.getHost() == null ? "file" : "ssh"; // git@host:org/repo.git
    }

    /** Checks that a private key can be used unattended, so a bad one is refused when it is saved. */
    public static void requireUsableKey(String privateKey) {
        try {
            keyPairs(privateKey);
        } catch (Exception exception) {
            throw invalid("The deploy key is not a private key this engine can read. Paste an unencrypted OpenSSH or "
                    + "PEM private key (Ed25519, ECDSA or RSA)");
        }
    }

    /** SHA256 fingerprint of a server key, as {@code ssh-keygen -lf} prints it; null without a key. */
    public static String fingerprint(String hostKey) {
        if (hostKey == null) return null;
        try {
            return KeyUtils.getFingerPrint(PublicKeyEntry.parsePublicKeyEntry(hostKey).resolvePublicKey(null, null, null));
        } catch (Exception exception) {
            return null;
        }
    }

    /** The commit the branch points at now, without downloading anything. */
    public Head head(Remote remote) {
        requireAllowed(remote.repository());
        return withRepository(remote, (repository, transport, ssh) -> {
            String ref = "refs/heads/" + remote.branch();
            try (FetchConnection connection = transport.openFetch(List.of(new RefSpec(ref)))) {
                Ref advertised = connection.getRef(ref);
                if (advertised != null && advertised.getObjectId() != null) {
                    return new Head(advertised.getObjectId().name(), ssh == null ? null : ssh.seen);
                }
            }
            // The first call asked for one branch only; a mistyped name must not read as an empty repository.
            try (FetchConnection connection = transport.openFetch()) {
                if (connection.getRefs().isEmpty()) throw new GitEmptyRepositoryException(remote.branch());
            }
            throw new GitRemoteException("Branch '" + remote.branch() + "' does not exist in the repository");
        });
    }

    /** Downloads the branch's latest commit (no history) and reads the project files in it. */
    public Checkout fetch(Remote remote) {
        requireAllowed(remote.repository());
        return withRepository(remote, (repository, transport, ssh) -> {
            return read(repository, download(repository, transport, remote));
        });
    }

    /** Checks that the credential may write, without sending anything. */
    public void requireWritable(Remote remote) {
        requireAllowed(remote.repository());
        withRepository(remote, (repository, transport, ssh) -> {
            try {
                transport.openPush().close();
            } catch (IOException exception) {
                throw new GitRemoteException("The " + credentialName(remote) + " can read this repository but not write "
                        + "to it. Give it write access, or keep Studio read-only for this project", exception);
            }
            return null;
        });
    }

    /**
     * Creates the branch in an empty repository, with a first commit that holds no file. Refused with
     * {@link GitPushMovedException} when the branch appeared meanwhile.
     */
    public Head createBranch(Remote remote, String author) {
        requireAllowed(remote.repository());
        return withRepository(remote, (repository, transport, ssh) -> {
            ObjectId commit = commit(repository, null, Map.of(), "Initial commit\n\nCreated by Abada Studio.\n",
                    List.of(author));
            send(repository, transport, remote, commit, ObjectId.zeroId());
            return new Head(commit.name(), ssh == null ? null : ssh.seen);
        });
    }

    /**
     * Adds one commit on top of {@code expected} and returns its id, or {@code expected} itself when the branch
     * already holds these files. Everything else in the repository is kept as it is.
     *
     * @param writes file contents by path; null deletes a file
     * @param editors the people who made the change, the author first
     */
    public String push(Remote remote, String expected, Map<String, byte[]> writes, String message,
            List<String> editors) {
        requireAllowed(remote.repository());
        return withRepository(remote, (repository, transport, ssh) -> {
            ObjectId parent = download(repository, transport, remote);
            if (!parent.name().equals(expected)) throw new GitPushMovedException();
            ObjectId commit = commit(repository, parent, writes, message, editors);
            if (commit.equals(parent)) return expected;
            send(repository, transport, remote, commit, parent);
            return commit.name();
        });
    }

    /** Moves the branch from {@code expected} (zero when it does not exist) to {@code commit}, never by force. */
    private void send(Repository repository, Transport transport, Remote remote, ObjectId commit, ObjectId expected)
            throws IOException {
        String ref = "refs/heads/" + remote.branch();
        RemoteRefUpdate update = new RemoteRefUpdate(repository, commit.name(), commit, ref, false, null, expected);
        PushResult result;
        try {
            result = transport.push(new Limits(repository.getDirectory().toPath(), properties.fetchTimeout(),
                    Long.MAX_VALUE), List.of(update));
        } catch (IOException exception) {
            log.debug("git_push_failed remote={}", remote, exception);
            throw new GitRemoteException("The changes could not be sent: " + describe(exception, remote)
                    + ". Check that the " + credentialName(remote) + " may write to the repository", exception);
        }
        switch (result.getRemoteUpdate(ref).getStatus()) {
            case OK, UP_TO_DATE -> { }
            case REJECTED_NONFASTFORWARD, REJECTED_REMOTE_CHANGED -> throw new GitPushMovedException();
            default -> throw new GitRemoteException("The Git server refused the commit on branch '"
                    + remote.branch() + "'" + reason(result.getRemoteUpdate(ref).getMessage(), result.getMessages())
                    + ". If the branch is protected, allow this " + credentialName(remote)
                    + " to push to it or link another branch");
        }
    }

    /** {@code parent} is null for the first commit of a repository. */
    private static ObjectId commit(Repository repository, ObjectId parent, Map<String, byte[]> writes, String message,
            List<String> editors) throws IOException {
        try (ObjectInserter inserter = repository.newObjectInserter(); RevWalk commits = new RevWalk(repository)) {
            ObjectId parentTree = parent == null ? null : commits.parseCommit(parent).getTree().getId();
            DirCache index = DirCache.newInCore();
            if (parentTree != null) {
                DirCacheBuilder all = index.builder();
                try (var reader = repository.newObjectReader()) {
                    all.addTree(new byte[0], DirCacheEntry.STAGE_0, reader, parentTree);
                }
                all.finish();
            }
            DirCacheEditor editor = index.editor();
            for (Map.Entry<String, byte[]> write : writes.entrySet()) {
                if (write.getValue() == null) {
                    editor.add(new DirCacheEditor.DeletePath(write.getKey()));
                    continue;
                }
                ObjectId blob = inserter.insert(Constants.OBJ_BLOB, write.getValue());
                editor.add(new DirCacheEditor.PathEdit(write.getKey()) {
                    @Override
                    public void apply(DirCacheEntry entry) {
                        if (!FileMode.EXECUTABLE_FILE.equals(entry.getFileMode())) {
                            entry.setFileMode(FileMode.REGULAR_FILE);
                        }
                        entry.setObjectId(blob);
                    }
                });
            }
            editor.finish();
            ObjectId tree = index.writeTree(inserter);
            if (tree.equals(parentTree)) return parent;

            java.time.Instant now = java.time.Instant.now();
            CommitBuilder commit = new CommitBuilder();
            commit.setTreeId(tree);
            if (parent != null) commit.setParentId(parent);
            commit.setAuthor(person(editors.getFirst(), now));
            commit.setCommitter(new PersonIdent("Abada Studio", "studio@" + MAIL_DOMAIN, now, java.time.ZoneOffset.UTC));
            StringBuilder text = new StringBuilder(message);
            if (editors.size() > 1) text.append('\n');
            editors.stream().skip(1).map(name -> person(name, now)).forEach(other -> text.append("Co-authored-by: ")
                    .append(other.getName()).append(" <").append(other.getEmailAddress()).append(">\n"));
            commit.setMessage(text.toString());
            ObjectId id = inserter.insert(commit);
            inserter.flush();
            return id;
        }
    }

    /** The Abada user name only: an address of a person is never written in a repository. */
    private static PersonIdent person(String username, java.time.Instant when) {
        String name = username.replaceAll("[<>\\p{Cntrl}]", " ").strip();
        String local = name.replaceAll("[^A-Za-z0-9._-]", "-");
        return new PersonIdent(name.isEmpty() ? "unknown" : name, (local.isEmpty() ? "unknown" : local) + "@"
                + MAIL_DOMAIN, when, java.time.ZoneOffset.UTC);
    }

    private static String credentialName(Remote remote) {
        return remote.authType() == AuthType.SSH_KEY ? "deploy key" : "token";
    }

    /** What the server says about a refused push, for example that the branch is protected. */
    private static String reason(String status, String messages) {
        String text = ((messages == null ? "" : messages) + " " + (status == null ? "" : status))
                .replaceAll("[\\p{Cntrl}\\s]+", " ").strip();
        if (text.isEmpty()) return "";
        return ": " + (text.length() > 300 ? text.substring(0, 300) + "…" : text);
    }

    private ObjectId download(Repository repository, Transport transport, Remote remote)
            throws IOException, GitAPIException {
        String ref = "refs/heads/" + remote.branch();
        transport.setDepth(1);
        transport.setTagOpt(TagOpt.NO_TAGS);
        Limits limits = new Limits(repository.getDirectory().toPath(), properties.fetchTimeout(),
                properties.maxDownloadBytes());
        try {
            transport.fetch(limits, List.of(new RefSpec("+" + ref + ":" + ref)));
        } catch (org.eclipse.jgit.errors.TransportException exception) {
            if (limits.stopped != null) throw new GitRemoteException(limits.stopped);
            throw exception;
        }
        if (limits.stopped != null) throw new GitRemoteException(limits.stopped);
        ObjectId commitId = repository.resolve(ref);
        if (commitId == null) {
            throw new GitRemoteException("Branch '" + remote.branch() + "' does not exist in the repository");
        }
        return commitId;
    }

    private Checkout read(Repository repository, ObjectId commitId) throws IOException {
        Map<String, byte[]> files = new TreeMap<>();
        TreeSet<String> folders = new TreeSet<>();
        long total = 0;
        try (RevWalk commits = new RevWalk(repository); TreeWalk walk = new TreeWalk(repository)) {
            RevCommit commit = commits.parseCommit(commitId);
            walk.addTree(commit.getTree());
            while (walk.next()) {
                String path = walk.getPathString();
                FileMode mode = walk.getFileMode(0);
                if (walk.isSubtree()) {
                    // The rest of the repository (sources, CI, documentation) is not part of the project.
                    if (walk.getDepth() > 0 || ProjectTreeService.SYSTEM_ROOT_FOLDER_NAMES.contains(path)) {
                        folders.add(path);
                        walk.enterSubtree();
                    }
                    continue;
                }
                // Links and submodules are never followed.
                if (!FileMode.REGULAR_FILE.equals(mode) && !FileMode.EXECUTABLE_FILE.equals(mode)) continue;
                ObjectLoader blob = repository.open(walk.getObjectId(0));
                total += blob.getSize();
                if (total > properties.maxBytes()) {
                    throw refused("The project files are larger than " + properties.maxBytes() + " bytes");
                }
                if (files.size() >= properties.maxEntries()) {
                    throw refused("The project holds more than " + properties.maxEntries() + " files");
                }
                byte[] content = blob.getBytes();
                if (content.length < 1024
                        && new String(content, StandardCharsets.ISO_8859_1).startsWith(LFS_POINTER)) {
                    throw refused(path + " is stored with Git LFS, which is not supported; commit the file itself");
                }
                files.put(path, content);
            }
            return new Checkout(commitId.name(), commit.getShortMessage(), files, folders);
        }
    }

    @FunctionalInterface
    private interface Work<T> {
        T run(Repository repository, Transport transport, ServerKeys ssh) throws IOException, GitAPIException;
    }

    private <T> T withRepository(Remote remote, Work<T> work) {
        Path directory = null;
        SshdSessionFactory sshFactory = null;
        try {
            directory = Files.createTempDirectory("abada-git-");
            File gitDirectory = directory.resolve("repo.git").toFile();
            try (Repository repository = new FileRepository(gitDirectory)) {
                repository.create(true);
                StoredConfig config = repository.getConfig();
                // A redirect could carry the token, or this call, to a server nobody allowed.
                config.setString("http", null, "followRedirects", "false");
                config.save();
                URIish uri = parse(remote.repository());
                ServerKeys keys = null;
                try (Transport transport = Transport.open(repository, uri)) {
                    transport.setTimeout(SOCKET_TIMEOUT_SECONDS);
                    if (transport instanceof SshTransport ssh) {
                        keys = new ServerKeys(remote.hostKey());
                        sshFactory = sshFactory(directory, remote, keys);
                        ssh.setSshSessionFactory(sshFactory);
                    }
                    transport.setCredentialsProvider(credentials(remote));
                    return work.run(repository, transport, keys);
                } catch (IOException exception) {
                    if (keys != null && keys.changed) {
                        throw new GitRemoteException("The SSH key of the Git server changed since the project was linked "
                                + "(it was " + fingerprint(remote.hostKey()) + "). If that is expected, link the "
                                + "repository again to accept the new key", exception);
                    }
                    throw exception;
                }
            }
        } catch (GitRemoteException | GitPushMovedException | ApiException exception) {
            throw exception;
        } catch (IOException | GitAPIException | RuntimeException exception) {
            log.debug("git_remote_failed remote={}", remote, exception);
            throw new GitRemoteException(describe(exception, remote), exception);
        } finally {
            if (sshFactory != null) sshFactory.close();
            delete(directory);
        }
    }

    private static CredentialsProvider credentials(Remote remote) {
        if (remote.authType() != AuthType.HTTPS_TOKEN) return null;
        String user = remote.username() == null || remote.username().isBlank() ? "git" : remote.username();
        return new UsernamePasswordCredentialsProvider(user, remote.secret());
    }

    private static SshdSessionFactory sshFactory(Path directory, Remote remote, ServerKeys keys) throws IOException {
        if (remote.authType() != AuthType.SSH_KEY) {
            throw new GitRemoteException("An SSH repository needs a deploy key");
        }
        List<KeyPair> pairs;
        try {
            pairs = keyPairs(remote.secret());
        } catch (Exception exception) {
            throw new GitRemoteException("The deploy key cannot be read", exception);
        }
        // Nothing comes from the engine user's ~/.ssh: only this key and this server key are used.
        Path home = Files.createDirectories(directory.resolve("home"));
        return new SshdSessionFactoryBuilder()
                .setHomeDirectory(home.toFile())
                .setSshDirectory(Files.createDirectories(home.resolve(".ssh")).toFile())
                .setPreferredAuthentications("publickey")
                .setConfigStoreFactory((homeDirectory, configFile, localUser) -> null)
                .setDefaultIdentities(ignored -> List.of())
                .setDefaultKeysProvider(ignored -> pairs)
                .setServerKeyDatabase((homeDirectory, sshDirectory) -> keys)
                .build(null);
    }

    private static List<KeyPair> keyPairs(String privateKey) throws Exception {
        String pem = privateKey.replace("\r\n", "\n").strip() + "\n";
        List<KeyPair> pairs = new ArrayList<>();
        Iterable<KeyPair> loaded = SecurityUtils.loadKeyPairIdentities(null, NamedResource.ofName("deploy key"),
                new ByteArrayInputStream(pem.getBytes(StandardCharsets.UTF_8)), FilePasswordProvider.EMPTY);
        if (loaded != null) loaded.forEach(pairs::add);
        if (pairs.isEmpty()) throw new IOException("no key");
        return pairs;
    }

    /** Accepts the first key seen when none is known (linking), then only that one. */
    private static final class ServerKeys implements ServerKeyDatabase {
        private final String expected;
        volatile String seen;
        volatile boolean changed;

        ServerKeys(String expected) {
            this.expected = expected;
        }

        @Override
        public List<PublicKey> lookup(String connectAddress, InetSocketAddress remoteAddress, Configuration config) {
            if (expected == null) return List.of();
            try {
                return List.of(PublicKeyEntry.parsePublicKeyEntry(expected).resolvePublicKey(null, null, null));
            } catch (Exception exception) {
                return List.of();
            }
        }

        @Override
        public boolean accept(String connectAddress, InetSocketAddress remoteAddress, PublicKey serverKey,
                Configuration config, CredentialsProvider provider) {
            String key = PublicKeyEntry.toString(serverKey);
            if (expected != null && !expected.equals(key)) {
                changed = true;
                return false;
            }
            seen = key;
            return true;
        }
    }

    /** Stops a download that takes too long or grows too large; JGit polls it while it receives objects. */
    private static final class Limits extends EmptyProgressMonitor {
        private final Path directory;
        private final long deadline;
        private final long maxBytes;
        private long nextSizeCheck;
        volatile String stopped;

        Limits(Path directory, Duration timeout, long maxBytes) {
            this.directory = directory;
            this.deadline = System.nanoTime() + timeout.toNanos();
            this.maxBytes = maxBytes;
            this.nextSizeCheck = System.nanoTime() + 500_000_000L;
        }

        @Override
        public boolean isCancelled() {
            if (stopped != null) return true;
            long now = System.nanoTime();
            if (now > deadline) {
                stopped = "Reading the repository took too long (ABADA_GIT_FETCH_TIMEOUT)";
            } else if (now > nextSizeCheck) {
                nextSizeCheck = now + 500_000_000L;
                if (size(directory) > maxBytes) {
                    stopped = "The repository is larger than " + maxBytes + " bytes (ABADA_GIT_MAX_DOWNLOAD_BYTES)";
                }
            }
            return stopped != null;
        }

        private static long size(Path directory) {
            try (Stream<Path> paths = Files.walk(directory)) {
                return paths.mapToLong(path -> path.toFile().isFile() ? path.toFile().length() : 0).sum();
            } catch (IOException | RuntimeException exception) {
                return 0;
            }
        }
    }

    private static String describe(Throwable exception, Remote remote) {
        String text = "";
        for (Throwable cause = exception; cause != null; cause = cause.getCause()) {
            text += " " + (cause.getMessage() == null ? cause.getClass().getSimpleName() : cause.getMessage());
        }
        String lower = text.toLowerCase(Locale.ROOT);
        if (lower.contains("not authorized") || lower.contains("authentication is required")
                || lower.contains("auth fail") || lower.contains("not permitted")
                || lower.contains("no more authentication methods") || lower.contains("cannot log in")) {
            return remote.authType() == AuthType.NONE
                    ? "The Git server asks for a login; give a token or a deploy key"
                    : "The Git server refused the " + (remote.authType() == AuthType.SSH_KEY ? "deploy key" : "token");
        }
        if (lower.contains("redirect")) {
            return "The Git server redirects this URL; use the address the repository has now";
        }
        if (lower.contains("not found") || lower.contains("does not exist") || lower.contains("does not appear")) {
            return "The repository was not found, or this " + (remote.authType() == AuthType.SSH_KEY ? "deploy key"
                    : "token") + " may not read it";
        }
        if (lower.contains("unknownhost") || lower.contains("unresolved") || lower.contains("unknown host")) {
            return "The Git server's name does not resolve from the engine";
        }
        if (lower.contains("pkix") || lower.contains("certificate") || lower.contains("secure connection")) {
            return "The Git server's TLS certificate is not trusted by the engine";
        }
        return "The Git server did not answer as expected";
    }

    private static URIish parse(String repository) {
        try {
            return new URIish(repository);
        } catch (java.net.URISyntaxException exception) {
            throw invalid("The repository URL is not valid");
        }
    }

    private static void delete(Path directory) {
        if (directory == null) return;
        try {
            org.springframework.util.FileSystemUtils.deleteRecursively(directory);
        } catch (IOException exception) {
            log.warn("git_temporary_directory_not_deleted reason={}", exception.getClass().getSimpleName());
        }
    }

    private static ApiException refused(String message) {
        return new ApiException(HttpStatus.BAD_REQUEST, ApiErrorCode.INVALID_REQUEST, message);
    }

    private static ApiException invalid(String message) {
        return new ApiException(HttpStatus.BAD_REQUEST, ApiErrorCode.INVALID_REQUEST, message);
    }

    /** Hides the system, user and JGit configuration files, and never writes one (the root filesystem may be read-only). */
    private static final class IsolatedSystemReader extends SystemReader.Delegate {
        IsolatedSystemReader(SystemReader delegate) {
            super(delegate);
        }

        @Override
        public FileBasedConfig openUserConfig(Config parent, FS fs) { return empty(parent, fs); }

        @Override
        public FileBasedConfig openSystemConfig(Config parent, FS fs) { return empty(parent, fs); }

        @Override
        public FileBasedConfig openJGitConfig(Config parent, FS fs) { return empty(parent, fs); }

        @Override
        public StoredConfig getUserConfig() { return empty(null, FS.DETECTED); }

        @Override
        public StoredConfig getSystemConfig() { return empty(null, FS.DETECTED); }

        @Override
        public StoredConfig getJGitConfig() { return empty(null, FS.DETECTED); }

        private static FileBasedConfig empty(Config parent, FS fs) {
            return new FileBasedConfig(parent, null, fs) {
                @Override public void load() throws IOException, ConfigInvalidException { /* nothing to read */ }
                @Override public void save() { /* nothing is kept */ }
                @Override public boolean isOutdated() { return false; }
            };
        }
    }
}
