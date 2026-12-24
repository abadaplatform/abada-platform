package com.abada.engine.project;

import com.abada.engine.api.ApiErrorCode;
import com.abada.engine.api.ApiException;
import com.abada.engine.audit.AdminAuditActions;
import com.abada.engine.audit.AdminAuditDetails;
import com.abada.engine.audit.AdminAuditRecorder;
import com.abada.engine.bpmn.compatibility.BpmnValidationException;
import com.abada.engine.entity.EntityTypeDocument;
import com.abada.engine.entity.EntityTypeService;
import com.abada.engine.persistence.entity.ProjectEntity;
import com.abada.engine.persistence.entity.ProjectFolderEntity;
import com.abada.engine.persistence.entity.ProjectMemberEntity.Role;
import com.abada.engine.persistence.entity.ProjectProcessDocumentEntity;
import com.abada.engine.persistence.entity.ProjectResourceEntity;
import com.abada.engine.persistence.repository.ProjectFolderRepository;
import com.abada.engine.persistence.repository.ProjectProcessDocumentRepository;
import com.abada.engine.persistence.repository.ProjectResourceRepository;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.SortedMap;
import java.util.SortedSet;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Consumer;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Git sync step G1: writes a project as a folder of plain files (the Studio
 * project tree plus {@code abada.project.yaml}) and reads such a folder back
 * through the existing document and tree services.
 *
 * <p>The folder is the source of the processes, not a backup: instances,
 * history, Insight data, task files, credentials and settings are never
 * written. Export is deterministic, so exporting the same project twice, or
 * exporting, importing into an empty project and exporting again, gives the
 * same bytes.
 *
 * <p>Import never overwrites a change made in Studio. The manifest records a
 * fingerprint of every document and resource as it was exported; an entry
 * whose Studio copy changed since then while the folder changed it too is a
 * conflict, and a conflict refuses the whole import before anything is
 * written. Import is additive: what exists in Studio and not in the folder is
 * left as it is.
 */
@Service
public class ProjectArchiveService {
    public static final String MANIFEST = "abada.project.yaml";
    public static final String FORMAT = "abada-project/v1";
    private static final String FORMS_ROOT = "forms";
    private static final Set<String> IGNORED_SEGMENTS = Set.of(".git", "__MACOSX", ".DS_Store", "Thumbs.db");

    /** The exported files by path, and every folder the project holds (empty ones included). */
    public record ExportedProject(String slug, SortedMap<String, byte[]> files, SortedSet<String> folders) {}

    public enum Action { CREATE, UPDATE, UNCHANGED, KEEP_STUDIO, CONFLICT }

    /** What an import did (or, on a dry run, would do) to one path. */
    public record Entry(String path, String type, Action action, String reason) {}

    public record ImportResult(boolean applied, List<Entry> entries, List<String> createdFolders,
            List<String> ignored, List<String> notInImport) {
        public List<Entry> conflicts() {
            return entries.stream().filter(entry -> entry.action() == Action.CONFLICT).toList();
        }
    }

    private final ProjectAccessService access;
    private final ProjectDocumentService documentService;
    private final ProjectTreeService treeService;
    private final ProjectFolderRepository folders;
    private final ProjectProcessDocumentRepository documents;
    private final ProjectResourceRepository resources;
    private final AdminAuditRecorder audit;
    private final ObjectMapper json = new ObjectMapper();
    private final YAMLMapper yaml = new YAMLMapper();

    public ProjectArchiveService(ProjectAccessService access, ProjectDocumentService documentService,
            ProjectTreeService treeService, ProjectFolderRepository folders,
            ProjectProcessDocumentRepository documents, ProjectResourceRepository resources,
            AdminAuditRecorder audit) {
        this.access = access;
        this.documentService = documentService;
        this.treeService = treeService;
        this.folders = folders;
        this.documents = documents;
        this.resources = resources;
        this.audit = audit;
    }

    // ------------------------------------------------------------------ export

    @Transactional(readOnly = true)
    public ExportedProject export(String projectId, boolean includeArchived) {
        ProjectEntity project = access.requireVisible(projectId);
        Snapshot snapshot = snapshot(projectId, includeArchived);
        SortedMap<String, byte[]> files = new TreeMap<>();
        snapshot.documents.forEach((path, document) -> files.put(path, documentBytes(document)));
        snapshot.resources.forEach((path, resource) -> files.put(path, resource.getContent()));
        files.put(MANIFEST, manifest(project, snapshot).getBytes(StandardCharsets.UTF_8));
        return new ExportedProject(project.getSlug(), files, new TreeSet<>(snapshot.folderIds.keySet()));
    }

    /**
     * The active files of a project with what identifies each one: the fingerprint covers the content and what only
     * the manifest records (description, kind, content type), and {@code processPaths} gives each process its file.
     */
    public record ProjectState(SortedMap<String, byte[]> files, SortedMap<String, String> fingerprints,
            SortedMap<String, String> processPaths, SortedSet<String> folders) {}

    @Transactional(readOnly = true)
    public ProjectState state(String projectId) {
        ProjectEntity project = access.requireVisible(projectId);
        Snapshot snapshot = snapshot(projectId, false);
        ProjectState state = new ProjectState(new TreeMap<>(), new TreeMap<>(), new TreeMap<>(),
                new TreeSet<>(snapshot.userFolders));
        snapshot.documents.forEach((path, document) -> {
            state.files.put(path, documentBytes(document));
            state.fingerprints.put(path, documentFingerprint(path, document.getDescription(), false,
                    normalizeSource(document.getAplSource())));
            state.processPaths.put(document.getProcessKey(), path);
        });
        snapshot.resources.forEach((path, resource) -> {
            state.files.put(path, resource.getContent());
            state.fingerprints.put(path, resourceFingerprint(path, resource.getKind(), resource.getContentType(),
                    resource.getContent()));
        });
        state.files.put(MANIFEST, manifest(project, snapshot).getBytes(StandardCharsets.UTF_8));
        return state;
    }

    /**
     * The manifest of the branch with the entries of {@code studioPaths} taken from Studio's (G4), so a file kept
     * from Studio also keeps its description, kind and content type.
     */
    public byte[] mergeManifests(byte[] branch, byte[] studio, Set<String> studioPaths, Set<String> folderPaths) {
        readManifest(branch); // the same errors as an import
        try {
            var mine = (com.fasterxml.jackson.databind.node.ObjectNode) yaml.readTree(studio);
            JsonNode read = branch == null ? null : yaml.readTree(branch);
            com.fasterxml.jackson.databind.node.ObjectNode merged;
            if (read instanceof com.fasterxml.jackson.databind.node.ObjectNode object) {
                merged = object;
            } else {
                merged = mine.deepCopy();
                merged.remove(List.of("documents", "resources"));
            }
            for (String section : List.of("documents", "resources")) {
                var target = merged.path(section) instanceof com.fasterxml.jackson.databind.node.ObjectNode object
                        ? object : merged.putObject(section);
                for (String path : studioPaths) {
                    JsonNode entry = mine.path(section).get(path);
                    if (entry == null) target.remove(path);
                    else target.set(path, entry);
                }
            }
            var folderList = merged.putArray("folders");
            folderPaths.forEach(folderList::add);
            return yaml.writeValueAsBytes(merged);
        } catch (java.io.IOException exception) {
            throw invalid(MANIFEST + " is not valid YAML");
        }
    }

    /** The folders a manifest lists. */
    public Set<String> manifestFolders(byte[] content) {
        return new TreeSet<>(readManifest(content).folders);
    }

    // ------------------------------------------------------------------ import

    /**
     * Imports a folder given as path to bytes. With {@code dryRun} nothing is
     * written and the result says what would happen. Conflicts refuse the
     * whole import with {@code 409}, listing every conflicting path.
     */
    @Transactional
    public ImportResult importFiles(String projectId, Map<String, byte[]> input, Set<String> inputFolders,
            boolean dryRun) {
        return apply(projectId, input, inputFolders, dryRun, false, false);
    }

    /**
     * Makes the project the same as the folder (G3): the folder wins over Studio, a file it no
     * longer holds is removed (a resource) or archived (a process document). With
     * {@code keepStudio}, used the first time a project follows a branch, anything that would be
     * overwritten or removed refuses the whole call with {@code 409} instead.
     */
    @Transactional
    public ImportResult mirrorFiles(String projectId, Map<String, byte[]> input, Set<String> inputFolders,
            boolean keepStudio) {
        return apply(projectId, input, inputFolders, false, true, keepStudio);
    }

    /** Where a process document sits in the project folder, or empty when the project has none with this key. */
    @Transactional(readOnly = true)
    public java.util.Optional<String> documentPath(String projectId, String processKey) {
        access.requireVisible(projectId);
        Snapshot snapshot = snapshot(projectId, true);
        return java.util.Optional.ofNullable(snapshot.documentsByKey.get(processKey)).map(snapshot::pathOf);
    }

    private ImportResult apply(String projectId, Map<String, byte[]> input, Set<String> inputFolders,
            boolean dryRun, boolean mirror, boolean keepStudio) {
        access.requireEditable(projectId, Role.MAINTAINER);
        Manifest manifest = readManifest(input.get(MANIFEST));
        manifest.mirror = mirror;
        Snapshot snapshot = snapshot(projectId, true);

        List<String> ignored = new ArrayList<>();
        SortedMap<String, byte[]> files = new TreeMap<>();
        for (Map.Entry<String, byte[]> file : input.entrySet()) {
            String path = normalizePath(file.getKey());
            if (path.equals(MANIFEST)) continue;
            if (isIgnored(path) || !importable(path, manifest)) {
                ignored.add(path);
                continue;
            }
            files.put(path, file.getValue());
        }
        SortedSet<String> wantedFolders = new TreeSet<>();
        for (String folder : manifest.folders) addFolderChain(wantedFolders, normalizePath(folder));
        for (String folder : inputFolders) {
            String path = normalizePath(folder);
            if (!isIgnored(path) && isUnderSystemRoot(path)) addFolderChain(wantedFolders, path);
        }
        for (String path : files.keySet()) {
            int slash = path.lastIndexOf('/');
            if (slash > 0) addFolderChain(wantedFolders, path.substring(0, slash));
        }

        List<Entry> entries = new ArrayList<>();
        List<Consumer<Map<String, String>>> writes = new ArrayList<>();
        Set<String> touchedDocuments = new java.util.HashSet<>();
        Set<String> touchedResources = new java.util.HashSet<>();
        Map<String, String> pathByKey = new HashMap<>();
        SortedMap<String, String> entityTypeKeys = entityTypeKeys(files, manifest, snapshot);
        // Entity Types that move run first, so the path they leave is free for the writes after them.
        List<Consumer<Map<String, String>>> moves = new ArrayList<>();
        for (Map.Entry<String, byte[]> file : files.entrySet()) {
            String path = file.getKey();
            if (isDocument(path, manifest)) {
                String source = new String(file.getValue(), StandardCharsets.UTF_8);
                String key = processKey(path, source);
                String previous = pathByKey.put(key, path);
                if (previous != null) {
                    throw new ApiException(HttpStatus.BAD_REQUEST, ApiErrorCode.INVALID_REQUEST,
                            "Two files declare process key '" + key + "': " + previous + " and " + path,
                            Map.of("paths", List.of(previous, path), "processKey", key));
                }
                touchedDocuments.add(key);
                planDocument(projectId, path, key, source, manifest, snapshot, entries, writes);
            } else if (entityTypeKeys.containsKey(path)) {
                touchedResources.add(path);
                String studioPath = planEntityType(projectId, path, file.getValue(), entityTypeKeys, manifest,
                        snapshot, entries, moves, writes);
                if (studioPath != null) touchedResources.add(studioPath);
            } else {
                touchedResources.add(path);
                planResource(projectId, path, file.getValue(), manifest, snapshot, entries, moves, writes);
            }
        }

        List<String> notInImport = new ArrayList<>();
        snapshot.documents.forEach((path, document) -> {
            if (touchedDocuments.contains(document.getProcessKey())) return;
            if (mirror && document.getStatus() == ProjectProcessDocumentEntity.Status.ARCHIVED) return;
            notInImport.add(path);
        });
        snapshot.resources.forEach((path, resource) -> {
            if (!touchedResources.contains(path)) notInImport.add(path);
        });
        List<String> createdFolders = wantedFolders.stream()
                .filter(path -> !snapshot.folderIds.containsKey(path)).toList();

        List<Entry> conflicts = entries.stream().filter(entry -> entry.action() == Action.CONFLICT).toList();
        if (!conflicts.isEmpty()) {
            throw new ApiException(HttpStatus.CONFLICT, ApiErrorCode.CONCURRENT_MODIFICATION,
                    conflicts.size() + " file(s) changed in Studio since they were exported; "
                            + "export again, merge, then import. Nothing was imported.",
                    Map.of("conflicts", conflicts.stream().map(entry -> Map.of(
                            "path", entry.path(), "type", entry.type(), "reason", entry.reason())).toList()));
        }
        notInImport.sort(null);
        if (keepStudio) requireNothingLost(entries, notInImport);
        if (dryRun) {
            return new ImportResult(false, entries, createdFolders, sorted(ignored), notInImport);
        }

        Map<String, String> folderIds = new HashMap<>(snapshot.folderIds);
        for (String path : wantedFolders) ensureFolder(projectId, path, folderIds);
        if (mirror) removeUntouched(projectId, snapshot, touchedDocuments, touchedResources);
        moves.forEach(move -> move.accept(folderIds));
        resources.flush();
        writes.forEach(write -> write.accept(folderIds));
        if (mirror) removeFoldersExcept(projectId, wantedFolders, snapshot);

        long changed = entries.stream().filter(entry -> entry.action() == Action.CREATE
                || entry.action() == Action.UPDATE).count();
        audit.recordSuccess(AdminAuditActions.PROJECT_IMPORT, AdminAuditActions.TARGET_PROJECT, projectId,
                projectId, AdminAuditDetails.create()
                        .put("created", entries.stream().filter(e -> e.action() == Action.CREATE).count())
                        .put("updated", entries.stream().filter(e -> e.action() == Action.UPDATE).count())
                        .put("unchanged", entries.size() - changed)
                        .put("foldersCreated", createdFolders.size())
                        .put("removed", mirror ? notInImport.size() : null));
        return new ImportResult(true, entries, createdFolders, sorted(ignored), notInImport);
    }

    /** The first synchronisation never drops work done in Studio unless the owner asked for it. */
    private static void requireNothingLost(List<Entry> entries, List<String> notInFolder) {
        List<Map<String, String>> lost = new ArrayList<>();
        for (Entry entry : entries) {
            if (entry.action() == Action.UPDATE) {
                lost.add(Map.of("path", entry.path(), "type", entry.type(), "reason", "differs from the copy in Studio"));
            }
        }
        for (String path : notInFolder) {
            lost.add(Map.of("path", path, "type", "", "reason", "is in Studio and not in the folder"));
        }
        if (lost.isEmpty()) return;
        throw new ApiException(HttpStatus.CONFLICT, ApiErrorCode.CONCURRENT_MODIFICATION,
                lost.size() + " file(s) in Studio would be overwritten or removed. Export the project and commit it, "
                        + "or link again and choose to replace what Studio holds. Nothing was changed.",
                Map.of("conflicts", lost));
    }

    /** Archives the active documents and deletes the resources the folder does not hold. */
    private void removeUntouched(String projectId, Snapshot snapshot, Set<String> touchedDocuments,
            Set<String> touchedResources) {
        for (ProjectProcessDocumentEntity document : snapshot.documents.values()) {
            if (touchedDocuments.contains(document.getProcessKey())
                    || document.getStatus() == ProjectProcessDocumentEntity.Status.ARCHIVED) continue;
            documentService.archive(projectId, document.getId(), document.getEntityVersion(), true);
        }
        snapshot.resources.forEach((path, resource) -> {
            if (!touchedResources.contains(path)) treeService.deleteResource(projectId, resource.getId());
        });
        // Hibernate would insert before it deletes; a file that replaces another may reuse its name or key.
        resources.flush();
    }

    /** Removes the user folders the folder does not hold; archived documents in them go to the project root. */
    private void removeFoldersExcept(String projectId, Set<String> wanted, Snapshot snapshot) {
        Set<String> gone = new java.util.HashSet<>();
        for (String path : snapshot.userFolders) {
            if (!wanted.contains(path)) gone.add(snapshot.folderIds.get(path));
        }
        if (gone.isEmpty()) return;
        for (ProjectProcessDocumentEntity document : documents.findByProjectIdOrderByProcessKeyAsc(projectId)) {
            if (document.getFolderId() != null && gone.contains(document.getFolderId())) document.setFolderId(null);
        }
        documents.flush();
        for (String path : snapshot.userFolders) {
            // Shallowest first; deleting a folder takes its sub-folders with it.
            String parent = parentOf(path);
            if (wanted.contains(path) || gone.contains(snapshot.folderIds.get(parent))) continue;
            treeService.deleteFolder(projectId, snapshot.folderIds.get(path));
        }
    }

    /** The revision the next step of the same import must name: the previous step's change is written first. */
    private long revisionOf(ProjectProcessDocumentEntity document) {
        documents.flush();
        return document.getEntityVersion();
    }

    private void planDocument(String projectId, String path, String key, String source, Manifest manifest,
            Snapshot snapshot, List<Entry> entries, List<Consumer<Map<String, String>>> writes) {
        ManifestDocument declared = manifest.documentByKey(key);
        if (declared == null) declared = manifest.documents.get(path);
        String folderPath = parentOf(path);
        String fileName = nameOf(path);
        ProjectProcessDocumentEntity existing = snapshot.documentsByKey.get(key);
        if (existing == null) {
            String description = declared == null ? "" : declared.description.strip();
            boolean archived = declared != null && declared.archived;
            entries.add(new Entry(path, "DOCUMENT", Action.CREATE, null));
            writes.add(folderIds -> {
                ProjectProcessDocumentEntity created = documentService.create(projectId, key, description,
                        source, folderPath == null ? null : folderIds.get(folderPath), fileName);
                if (archived) documentService.archive(projectId, created.getId(), created.getEntityVersion(), true);
            });
            return;
        }
        String description = declared == null ? existing.getDescription() : declared.description;
        boolean archived = declared == null
                ? !manifest.mirror && existing.getStatus() == ProjectProcessDocumentEntity.Status.ARCHIVED : declared.archived;
        String local = documentFingerprint(path, description, archived, normalizeSource(source));
        String studio = documentFingerprint(snapshot.pathOf(existing), existing.getDescription(),
                existing.getStatus() == ProjectProcessDocumentEntity.Status.ARCHIVED,
                normalizeSource(existing.getAplSource()));
        String base = declared == null ? null : declared.fingerprint;
        Action action = decide(local, studio, base, manifest.mirror);
        entries.add(new Entry(path, "DOCUMENT", action, reason(action, base)));
        if (action != Action.UPDATE) return;
        String documentId = existing.getId();
        writes.add(folderIds -> {
            ProjectProcessDocumentEntity document = documentService.get(projectId, documentId);
            if (document.getStatus() == ProjectProcessDocumentEntity.Status.ARCHIVED) {
                document = documentService.archive(projectId, documentId, revisionOf(document), false);
            }
            if (!normalizeSource(document.getAplSource()).equals(normalizeSource(source))
                    || !document.getDescription().equals(description.strip())) {
                document = documentService.save(projectId, documentId, revisionOf(document),
                        description, source);
            }
            if (!fileName.equals(document.getFileName())) {
                document = documentService.rename(projectId, documentId, revisionOf(document), fileName);
            }
            String folderId = folderPath == null ? null : folderIds.get(folderPath);
            if (!Objects.equals(folderId, document.getFolderId())) {
                document = documentService.move(projectId, documentId, revisionOf(document), folderId);
            }
            if (archived) documentService.archive(projectId, documentId, revisionOf(document), true);
        });
    }

    private void planResource(String projectId, String path, byte[] content, Manifest manifest,
            Snapshot snapshot, List<Entry> entries, List<Consumer<Map<String, String>>> moves,
            List<Consumer<Map<String, String>>> writes) {
        ManifestResource declared = manifest.resources.get(path);
        String folderPath = parentOf(path);
        String name = nameOf(path);
        ProjectResourceEntity existing = snapshot.resources.get(path);
        if (existing == null) {
            ProjectResourceEntity.Kind kind = declared != null && declared.kind != null ? declared.kind
                    : inferKind(path);
            String contentType = declared != null && declared.contentType != null ? declared.contentType
                    : inferContentType(path);
            entries.add(new Entry(path, kind.name(), Action.CREATE, null));
            writes.add(folderIds -> treeService.createResource(projectId,
                    folderPath == null ? null : folderIds.get(folderPath), name, contentType, kind, content));
            return;
        }
        String contentType = declared != null && declared.contentType != null ? declared.contentType
                : existing.getContentType();
        if (manifest.mirror && declared != null && declared.kind != null && declared.kind != existing.getKind()) {
            entries.add(new Entry(path, declared.kind.name(), Action.UPDATE, null));
            moves.add(folderIds -> treeService.deleteResource(projectId, existing.getId()));
            writes.add(folderIds -> treeService.createResource(projectId,
                    folderPath == null ? null : folderIds.get(folderPath), name, contentType, declared.kind, content));
            return;
        }
        String local = resourceFingerprint(path, existing.getKind(), contentType, content);
        String studio = resourceFingerprint(path, existing.getKind(), existing.getContentType(),
                existing.getContent());
        String base = declared == null ? null : declared.fingerprint;
        Action action = decide(local, studio, base, manifest.mirror);
        if (action == Action.CONFLICT && declared != null && declared.kind != null
                && declared.kind != existing.getKind()) {
            entries.add(new Entry(path, existing.getKind().name(), action,
                    "is a " + existing.getKind() + " in Studio and a " + declared.kind + " in the folder"));
            return;
        }
        entries.add(new Entry(path, existing.getKind().name(), action, reason(action, base)));
        if (action != Action.UPDATE) return;
        String resourceId = existing.getId();
        writes.add(folderIds -> {
            ProjectResourceEntity resource = treeService.requireResource(projectId, resourceId);
            treeService.replaceResource(projectId, resourceId, resource.getEntityVersion(), contentType, content);
        });
    }

    /**
     * The Entity Type files of the folder, path to type key. Each one is
     * checked as a save would check it, so an invalid type or a key used twice
     * refuses the import (and the dry run) with the path, before any write.
     */
    private static SortedMap<String, String> entityTypeKeys(Map<String, byte[]> files, Manifest manifest,
            Snapshot snapshot) {
        SortedMap<String, String> keys = new TreeMap<>();
        Map<String, String> pathByKey = new HashMap<>();
        files.forEach((path, content) -> {
            if (isDocument(path, manifest) || !isEntityType(path, manifest, snapshot)) return;
            String key;
            try {
                key = EntityTypeDocument.parse(content).key();
            } catch (EntityTypeDocument.InvalidEntityTypeException exception) {
                throw new ApiException(HttpStatus.BAD_REQUEST, ApiErrorCode.INVALID_REQUEST,
                        "Entity Type is not valid: " + path + ": " + exception.getMessage(),
                        Map.of("path", path, "issues", EntityTypeService.details(exception)));
            }
            String previous = pathByKey.put(key, path);
            if (previous != null) {
                throw new ApiException(HttpStatus.BAD_REQUEST, ApiErrorCode.INVALID_REQUEST,
                        "Two files declare entity type key '" + key + "': " + previous + " and " + path,
                        Map.of("paths", List.of(previous, path), "typeKey", key));
            }
            keys.put(path, key);
        });
        return keys;
    }

    /** What Studio holds at the path decides first, then the manifest, then the file name. */
    private static boolean isEntityType(String path, Manifest manifest, Snapshot snapshot) {
        ManifestResource declared = manifest.resources.get(path);
        ProjectResourceEntity.Kind declaredKind = declared == null ? null : declared.kind;
        ProjectResourceEntity existing = snapshot.resources.get(path);
        if (existing != null) {
            return existing.getKind() == ProjectResourceEntity.Kind.ENTITY_TYPE
                    && (declaredKind == null || declaredKind == ProjectResourceEntity.Kind.ENTITY_TYPE);
        }
        return (declaredKind != null ? declaredKind : inferKind(path)) == ProjectResourceEntity.Kind.ENTITY_TYPE;
    }

    /**
     * Plans one Entity Type. Like a process, it is matched by its key, so a
     * file moved or renamed in the folder moves the type in Studio instead of
     * clashing with it; a file whose key is new to the project falls back to
     * the type at the same path (the key was edited).
     *
     * @return the path of the matched type in Studio, or null for a new one
     */
    private String planEntityType(String projectId, String path, byte[] content, Map<String, String> keys,
            Manifest manifest, Snapshot snapshot, List<Entry> entries, List<Consumer<Map<String, String>>> moves,
            List<Consumer<Map<String, String>>> writes) {
        String studioPath = snapshot.entityTypePathByKey.get(keys.get(path));
        if (studioPath == null && snapshot.resources.containsKey(path)
                && !keys.containsValue(snapshot.entityTypeKeyByPath.get(path))) {
            studioPath = path;
        }
        String type = ProjectResourceEntity.Kind.ENTITY_TYPE.name();
        String folderPath = parentOf(path);
        String name = nameOf(path);
        ManifestResource declared = studioPath == null ? null : manifest.resources.get(studioPath);
        if (declared == null) declared = manifest.resources.get(path);
        String declaredContentType = declared == null ? null : declared.contentType;
        if (studioPath == null) {
            String contentType = declaredContentType != null ? declaredContentType : inferContentType(path);
            entries.add(new Entry(path, type, Action.CREATE, null));
            writes.add(folderIds -> treeService.createResource(projectId,
                    folderPath == null ? null : folderIds.get(folderPath), name, contentType,
                    ProjectResourceEntity.Kind.ENTITY_TYPE, content));
            return null;
        }
        ProjectResourceEntity existing = snapshot.resources.get(studioPath);
        String contentType = declaredContentType != null ? declaredContentType : existing.getContentType();
        String local = resourceFingerprint(path, existing.getKind(), contentType, content);
        String studio = resourceFingerprint(studioPath, existing.getKind(), existing.getContentType(),
                existing.getContent());
        String base = declared == null ? null : declared.fingerprint;
        Action action = decide(local, studio, base, manifest.mirror);
        entries.add(new Entry(path, type, action, reason(action, base)));
        if (action != Action.UPDATE) return studioPath;
        String resourceId = existing.getId();
        if (manifest.mirror && !path.equals(studioPath)) {
            // Recreated rather than moved, so two types can also swap their paths in one commit.
            moves.add(folderIds -> treeService.deleteResource(projectId, resourceId));
            writes.add(folderIds -> treeService.createResource(projectId,
                    folderPath == null ? null : folderIds.get(folderPath), name, contentType,
                    ProjectResourceEntity.Kind.ENTITY_TYPE, content));
            return studioPath;
        }
        (path.equals(studioPath) ? writes : moves).add(folderIds -> {
            ProjectResourceEntity resource = treeService.requireResource(projectId, resourceId);
            String folderId = folderPath == null ? null : folderIds.get(folderPath);
            if (!Objects.equals(folderId, resource.getFolderId())) {
                treeService.moveResource(projectId, resourceId, resource.getEntityVersion(), folderId);
                resource = treeService.requireResource(projectId, resourceId);
            }
            if (!name.equals(resource.getName())) {
                treeService.renameResource(projectId, resourceId, resource.getEntityVersion(), name);
                resource = treeService.requireResource(projectId, resourceId);
            }
            treeService.replaceResource(projectId, resourceId, resource.getEntityVersion(), contentType, content);
        });
        return studioPath;
    }

    /**
     * Three-way decision against the fingerprint the export recorded: the same
     * on both sides is unchanged; changed only in Studio keeps Studio's copy;
     * changed only in the folder is applied; changed on both sides, or an
     * existing entry the folder has no record of, is a conflict. A mirror takes
     * the folder's copy whatever the base says.
     */
    private static Action decide(String local, String studio, String base, boolean mirror) {
        if (local.equals(studio)) return Action.UNCHANGED;
        if (mirror) return Action.UPDATE;
        if (base == null) return Action.CONFLICT;
        if (local.equals(base)) return Action.KEEP_STUDIO;
        if (studio.equals(base)) return Action.UPDATE;
        return Action.CONFLICT;
    }

    private static String reason(Action action, String base) {
        return switch (action) {
            case CONFLICT -> base == null ? "exists in Studio with other content and the manifest has no record of it"
                    : "changed in Studio and in the folder since the export";
            case KEEP_STUDIO -> "changed in Studio since the export; the folder still has the exported copy";
            default -> null;
        };
    }

    private void ensureFolder(String projectId, String path, Map<String, String> ids) {
        if (ids.containsKey(path)) return;
        String parent = parentOf(path);
        if (parent == null) {
            throw new ApiException(HttpStatus.BAD_REQUEST, ApiErrorCode.INVALID_REQUEST,
                    "The project root holds only the system folders: " + path);
        }
        ensureFolder(projectId, parent, ids);
        ProjectFolderEntity created = treeService.createFolder(projectId, ids.get(parent), nameOf(path));
        ids.put(path, created.getId());
    }

    // ---------------------------------------------------------------- snapshot

    /** The project tree as paths, with the same names Studio shows. */
    private final class Snapshot {
        final Map<String, String> folderIds = new TreeMap<>();
        final Map<String, String> folderPaths = new HashMap<>();
        final SortedMap<String, ProjectProcessDocumentEntity> documents = new TreeMap<>();
        final Map<String, ProjectProcessDocumentEntity> documentsByKey = new HashMap<>();
        final Map<String, String> documentPaths = new HashMap<>();
        final SortedMap<String, ProjectResourceEntity> resources = new TreeMap<>();
        final Map<String, String> entityTypePathByKey = new HashMap<>();
        final Map<String, String> entityTypeKeyByPath = new HashMap<>();
        final SortedSet<String> userFolders = new TreeSet<>();

        String pathOf(ProjectProcessDocumentEntity document) {
            return documentPaths.get(document.getId());
        }
    }

    private Snapshot snapshot(String projectId, boolean includeArchived) {
        Snapshot snapshot = new Snapshot();
        Map<String, ProjectFolderEntity> byId = new HashMap<>();
        List<ProjectFolderEntity> all = folders.findByProjectIdOrderByNameAsc(projectId);
        for (ProjectFolderEntity folder : all) byId.put(folder.getId(), folder);
        for (ProjectFolderEntity folder : all) {
            String path = folderPath(byId, folder);
            snapshot.folderIds.put(path, folder.getId());
            snapshot.folderPaths.put(folder.getId(), path);
            if (!folder.isSystemFolder()) snapshot.userFolders.add(path);
        }
        for (ProjectResourceEntity resource : resources.findByProjectIdOrderByNameAsc(projectId)) {
            String path = join(folderOf(snapshot, resource.getFolderId()), resource.getName());
            snapshot.resources.put(path, resource);
            if (resource.getKind() != ProjectResourceEntity.Kind.ENTITY_TYPE) continue;
            try {
                String key = EntityTypeDocument.parse(resource.getContent()).key();
                snapshot.entityTypePathByKey.put(key, path);
                snapshot.entityTypeKeyByPath.put(path, key);
            } catch (EntityTypeDocument.InvalidEntityTypeException unreadable) {
                // Saved before a rule tightened: it holds no key and is matched by path only.
            }
        }
        Set<String> taken = new java.util.HashSet<>(snapshot.resources.keySet());
        for (ProjectProcessDocumentEntity document : documents.findByProjectIdOrderByProcessKeyAsc(projectId)) {
            snapshot.documentsByKey.put(document.getProcessKey(), document);
            boolean archived = document.getStatus() == ProjectProcessDocumentEntity.Status.ARCHIVED;
            String folder = folderOf(snapshot, document.getFolderId());
            String path = join(folder, safeName(document.getFileName() != null ? document.getFileName()
                    : document.getName() + ProjectTreeService.DEFAULT_DOCUMENT_EXTENSION));
            if (!taken.add(path)) {
                path = join(folder, document.getProcessKey() + ProjectTreeService.DEFAULT_DOCUMENT_EXTENSION);
                taken.add(path);
            }
            snapshot.documentPaths.put(document.getId(), path);
            if (!archived || includeArchived) snapshot.documents.put(path, document);
        }
        return snapshot;
    }

    private static String folderOf(Snapshot snapshot, String folderId) {
        return folderId == null ? null : snapshot.folderPaths.get(folderId);
    }

    private static String folderPath(Map<String, ProjectFolderEntity> byId, ProjectFolderEntity folder) {
        List<String> segments = new ArrayList<>();
        ProjectFolderEntity current = folder;
        while (current != null) {
            segments.add(0, current.getName());
            current = current.getParentId() == null ? null : byId.get(current.getParentId());
        }
        return String.join("/", segments);
    }

    // ---------------------------------------------------------------- manifest

    private String manifest(ProjectEntity project, Snapshot snapshot) {
        StringBuilder out = new StringBuilder();
        out.append("# Abada project. Written by Studio on export; keep it next to the project files.\n");
        out.append("# Fingerprints record each file as exported, so an import never overwrites\n");
        out.append("# a change made in Studio since then.\n");
        out.append("format: ").append(quote(FORMAT)).append('\n');
        out.append("name: ").append(quote(project.getName())).append('\n');
        out.append("description: ").append(quote(project.getDescription() == null ? ""
                : project.getDescription())).append('\n');
        if (snapshot.userFolders.isEmpty()) {
            out.append("folders: []\n");
        } else {
            out.append("folders:\n");
            for (String folder : snapshot.userFolders) out.append("  - ").append(quote(folder)).append('\n');
        }
        if (snapshot.documents.isEmpty()) {
            out.append("documents: {}\n");
        } else {
            out.append("documents:\n");
            snapshot.documents.forEach((path, document) -> {
                boolean archived = document.getStatus() == ProjectProcessDocumentEntity.Status.ARCHIVED;
                out.append("  ").append(quote(path)).append(":\n");
                out.append("    key: ").append(quote(document.getProcessKey())).append('\n');
                if (!document.getDescription().isEmpty()) {
                    out.append("    description: ").append(quote(document.getDescription())).append('\n');
                }
                if (archived) out.append("    archived: true\n");
                out.append("    fingerprint: ").append(quote(documentFingerprint(path, document.getDescription(),
                        archived, normalizeSource(document.getAplSource())))).append('\n');
            });
        }
        if (snapshot.resources.isEmpty()) {
            out.append("resources: {}\n");
        } else {
            out.append("resources:\n");
            snapshot.resources.forEach((path, resource) -> {
                out.append("  ").append(quote(path)).append(":\n");
                out.append("    kind: ").append(quote(resource.getKind().name())).append('\n');
                out.append("    contentType: ").append(quote(resource.getContentType())).append('\n');
                out.append("    fingerprint: ").append(quote(resourceFingerprint(path, resource.getKind(),
                        resource.getContentType(), resource.getContent()))).append('\n');
            });
        }
        return out.toString();
    }

    private record ManifestDocument(String key, String description, boolean archived, String fingerprint) {}

    private record ManifestResource(ProjectResourceEntity.Kind kind, String contentType, String fingerprint) {}

    private static final class Manifest {
        /** The folder is the source and replaces what Studio holds (G3). */
        boolean mirror;
        final List<String> folders = new ArrayList<>();
        final Map<String, ManifestDocument> documents = new LinkedHashMap<>();
        final Map<String, ManifestResource> resources = new LinkedHashMap<>();

        ManifestDocument documentByKey(String key) {
            for (ManifestDocument document : documents.values()) {
                if (key.equals(document.key)) return document;
            }
            return null;
        }
    }

    private Manifest readManifest(byte[] content) {
        Manifest manifest = new Manifest();
        if (content == null) return manifest;
        JsonNode root;
        try {
            root = yaml.readTree(content);
        } catch (java.io.IOException exception) {
            throw invalid(MANIFEST + " is not valid YAML");
        }
        if (root == null || root.isMissingNode() || root.isNull()) return manifest;
        if (!root.isObject()) throw invalid(MANIFEST + " must be a mapping");
        String format = root.path("format").asText("");
        if (!FORMAT.equals(format)) {
            throw invalid(MANIFEST + " format must be '" + FORMAT + "', found '" + format + "'");
        }
        for (JsonNode folder : root.path("folders")) manifest.folders.add(folder.asText());
        Iterator<Map.Entry<String, JsonNode>> docs = root.path("documents").fields();
        while (docs.hasNext()) {
            Map.Entry<String, JsonNode> entry = docs.next();
            JsonNode node = entry.getValue();
            manifest.documents.put(normalizePath(entry.getKey()), new ManifestDocument(
                    text(node, "key"), node.path("description").asText(""),
                    node.path("archived").asBoolean(false), text(node, "fingerprint")));
        }
        Iterator<Map.Entry<String, JsonNode>> res = root.path("resources").fields();
        while (res.hasNext()) {
            Map.Entry<String, JsonNode> entry = res.next();
            JsonNode node = entry.getValue();
            String kind = text(node, "kind");
            ProjectResourceEntity.Kind parsed = null;
            if (kind != null) {
                try {
                    parsed = ProjectResourceEntity.Kind.valueOf(kind);
                } catch (IllegalArgumentException exception) {
                    throw invalid(MANIFEST + ": unknown resource kind '" + kind + "' for " + entry.getKey());
                }
            }
            manifest.resources.put(normalizePath(entry.getKey()),
                    new ManifestResource(parsed, text(node, "contentType"), text(node, "fingerprint")));
        }
        return manifest;
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value == null || value.isNull() ? null : value.asText();
    }

    private String quote(String value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException(exception);
        }
    }

    // ------------------------------------------------------------------ paths

    /** Rejects absolute paths, '..', backslashes and empty segments; strips a leading "./". */
    static String normalizePath(String raw) {
        String path = raw == null ? "" : raw;
        while (path.startsWith("./")) path = path.substring(2);
        while (path.endsWith("/")) path = path.substring(0, path.length() - 1);
        if (path.isEmpty() || path.startsWith("/") || path.contains("\\") || path.contains("\0")) {
            throw invalid("Invalid path in the project folder: '" + raw + "'");
        }
        for (String segment : path.split("/", -1)) {
            if (segment.isEmpty() || segment.equals(".") || segment.equals("..") || segment.length() > 255) {
                throw invalid("Invalid path in the project folder: '" + raw + "'");
            }
        }
        return path;
    }

    private static boolean isIgnored(String path) {
        for (String segment : path.split("/")) {
            if (IGNORED_SEGMENTS.contains(segment)) return true;
        }
        return false;
    }

    private static boolean isUnderSystemRoot(String path) {
        String root = path.contains("/") ? path.substring(0, path.indexOf('/')) : path;
        return ProjectTreeService.SYSTEM_ROOT_FOLDER_NAMES.contains(root);
    }

    /** Files under the six system folders, plus root-level files the manifest lists. */
    private static boolean importable(String path, Manifest manifest) {
        if (path.contains("/")) return isUnderSystemRoot(path);
        return manifest.documents.containsKey(path) || manifest.resources.containsKey(path);
    }

    private static boolean isDocument(String path, Manifest manifest) {
        if (manifest.resources.containsKey(path)) return false;
        if (manifest.documents.containsKey(path)) return true;
        String lower = path.toLowerCase(Locale.ROOT);
        return lower.endsWith(".apl.yaml") || lower.endsWith(".apl.yml");
    }

    private static void addFolderChain(SortedSet<String> target, String path) {
        String current = path;
        while (current != null && !ProjectTreeService.SYSTEM_ROOT_FOLDER_NAMES.contains(current)) {
            if (!isUnderSystemRoot(current)) {
                throw invalid("Folders must sit inside one of the system folders "
                        + ProjectTreeService.SYSTEM_ROOT_FOLDER_NAMES + ": " + path);
            }
            target.add(current);
            current = parentOf(current);
        }
    }

    private static String parentOf(String path) {
        int slash = path.lastIndexOf('/');
        return slash < 0 ? null : path.substring(0, slash);
    }

    private static String nameOf(String path) {
        return path.substring(path.lastIndexOf('/') + 1);
    }

    private static String join(String parent, String name) {
        return parent == null || parent.isEmpty() ? name : parent + "/" + name;
    }

    private static String safeName(String name) {
        String value = name.replace('/', '-').replace('\\', '-');
        return value.equals(".") || value.equals("..") || value.isBlank() ? "document" : value;
    }

    private static ProjectResourceEntity.Kind inferKind(String path) {
        if (path.startsWith(FORMS_ROOT + "/") && path.toLowerCase(Locale.ROOT).endsWith(".json")) {
            return ProjectResourceEntity.Kind.FORM;
        }
        String lower = path.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".entity.yaml") || lower.endsWith(".entity.yml")) {
            return ProjectResourceEntity.Kind.ENTITY_TYPE;
        }
        return ProjectResourceEntity.Kind.RESOURCE;
    }

    private static String inferContentType(String path) {
        String lower = path.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".json")) return "application/json";
        if (lower.endsWith(".yaml") || lower.endsWith(".yml")) return "application/yaml";
        if (lower.endsWith(".md")) return "text/markdown";
        if (lower.endsWith(".txt")) return "text/plain";
        if (lower.endsWith(".csv")) return "text/csv";
        String guessed = java.net.URLConnection.guessContentTypeFromName(nameOf(path));
        return guessed == null ? "application/octet-stream" : guessed;
    }

    // ------------------------------------------------------------- documents

    private String processKey(String path, String source) {
        try {
            return documentService.processKeyOf(source);
        } catch (BpmnValidationException exception) {
            throw new ApiException(HttpStatus.BAD_REQUEST, ApiErrorCode.BPMN_VALIDATION_FAILED,
                    "Process document is not valid APL: " + path,
                    Map.of("path", path, "issues", exception.getIssues()));
        } catch (ApiException exception) {
            throw new ApiException(exception.status(), exception.code(),
                    exception.getMessage() + ": " + path, Map.of("path", path));
        }
    }

    /** APL source as exported: as saved, with exactly one final newline. */
    public static String normalizeSource(String source) {
        String value = source == null ? "" : source;
        int end = value.length();
        while (end > 0 && (value.charAt(end - 1) == '\n' || value.charAt(end - 1) == '\r')) end--;
        return value.substring(0, end) + "\n";
    }

    private static byte[] documentBytes(ProjectProcessDocumentEntity document) {
        return normalizeSource(document.getAplSource()).getBytes(StandardCharsets.UTF_8);
    }

    private static String documentFingerprint(String path, String description, boolean archived, String source) {
        return fingerprint(("document\0" + path + "\0" + (description == null ? "" : description.strip()) + "\0"
                + archived + "\0").getBytes(StandardCharsets.UTF_8), source.getBytes(StandardCharsets.UTF_8));
    }

    private static String resourceFingerprint(String path, ProjectResourceEntity.Kind kind, String contentType,
            byte[] content) {
        return fingerprint(("resource\0" + path + "\0" + kind.name() + "\0"
                + (contentType == null ? "" : contentType.strip()) + "\0").getBytes(StandardCharsets.UTF_8),
                content);
    }

    private static String fingerprint(byte[] header, byte[] content) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digest.update(header);
            digest.update(content);
            StringBuilder hex = new StringBuilder("sha256:");
            for (byte value : digest.digest()) hex.append(String.format("%02x", value));
            return hex.toString();
        } catch (java.security.NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 unavailable", exception);
        }
    }

    private static List<String> sorted(List<String> values) {
        List<String> copy = new ArrayList<>(values);
        copy.sort(null);
        return copy;
    }

    private static ApiException invalid(String message) {
        return new ApiException(HttpStatus.BAD_REQUEST, ApiErrorCode.INVALID_REQUEST, message);
    }
}
