package com.abada.engine.persistence.repository;

import com.abada.engine.persistence.entity.ProjectGitLinkEntity;
import jakarta.persistence.LockModeType;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface ProjectGitLinkRepository extends JpaRepository<ProjectGitLinkEntity, String> {

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select l from ProjectGitLinkEntity l where l.projectId = :projectId")
    Optional<ProjectGitLinkEntity> findForUpdate(@Param("projectId") String projectId);

    /** Due links nobody holds, of active projects, locked so replicas claim disjoint rows. */
    @Query(value = "select l.* from project_git_links l where l.next_check_at <= :now "
            + "and (l.lease_expires_at is null or l.lease_expires_at < :now) "
            + "and exists (select 1 from projects p where p.id = l.project_id and p.status = 'ACTIVE') "
            + "order by l.next_check_at, l.project_id limit :batch for update skip locked", nativeQuery = true)
    List<ProjectGitLinkEntity> claimDue(@Param("now") Instant now, @Param("batch") int batch);

    Optional<ProjectGitLinkEntity> findByWebhookId(String webhookId);

    /** A webhook: check the branch at the next tick, also when a check is running now. */
    @Modifying
    @Query("update ProjectGitLinkEntity l set l.checkRequested = true, l.nextCheckAt = :now "
            + "where l.projectId = :projectId")
    int requestCheck(@Param("projectId") String projectId, @Param("now") Instant now);

    /** Hands back the leases of a replica that shuts down. */
    @Modifying
    @Query("update ProjectGitLinkEntity l set l.leaseOwner = null, l.leaseExpiresAt = null "
            + "where l.leaseOwner = :owner")
    int releaseLeases(@Param("owner") String owner);
}
