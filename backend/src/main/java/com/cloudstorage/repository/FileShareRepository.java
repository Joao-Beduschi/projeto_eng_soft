package com.cloudstorage.repository;

import com.cloudstorage.dto.FileShareResponse;
import com.cloudstorage.dto.SharedByMeFile;
import com.cloudstorage.dto.SharedFileResponse;
import com.cloudstorage.model.FileShareRecord;
import com.cloudstorage.model.SharePermission;
import com.cloudstorage.repository.entity.FileShareEntity;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

public interface FileShareRepository extends JpaRepository<FileShareEntity, UUID> {
    Optional<FileShareEntity> findByFileIdAndRecipientUserId(UUID fileId, UUID recipientUserId);

    Optional<FileShareEntity> findByIdAndFileId(UUID id, UUID fileId);

    @Query("""
            select new com.cloudstorage.dto.FileShareResponse(
                s.id, s.fileId, u.email, u.displayName, s.permission, s.createdAt
            )
            from FileShareEntity s
            join s.recipient u
            where s.fileId = :fileId
            order by s.createdAt, s.id
            """)
    List<FileShareResponse> listForFile(@Param("fileId") UUID fileId);

    @Query("""
            select new com.cloudstorage.dto.SharedFileResponse(
                f.id, f.name, f.sizeBytes, f.mimeType, f.sha256,
                s.permission, o.email, o.displayName, s.createdAt,
                v.versionNumber, f.updatedAt
            )
            from FileShareEntity s
            join s.file f
            join f.owner o
            left join f.currentVersion v
            where s.recipientUserId = :recipientUserId
              and f.status = 'ready'
            order by s.createdAt desc, s.id
            """)
    Page<SharedFileResponse> listSharedWithUser(@Param("recipientUserId") UUID recipientUserId, Pageable pageable);

    default List<SharedFileResponse> listSharedWithUser(UUID recipientUserId) {
        return listSharedWithUser(recipientUserId, Pageable.unpaged()).getContent();
    }

    @Query(value = """
            select new com.cloudstorage.dto.SharedByMeFile(f.id, f.name, count(s))
            from FileShareEntity s
            join s.file f
            where f.ownerId = :ownerId and f.status = 'ready'
            group by f.id, f.name, f.updatedAt
            order by f.updatedAt desc, f.id
            """, countQuery = """
            select count(distinct f.id)
            from FileShareEntity s
            join s.file f
            where f.ownerId = :ownerId and f.status = 'ready'
            """)
    Page<SharedByMeFile> listSharedByOwner(@Param("ownerId") UUID ownerId, Pageable pageable);

    @Query("""
            select new com.cloudstorage.dto.FileShareResponse(
                s.id, s.fileId, u.email, u.displayName, s.permission, s.createdAt
            )
            from FileShareEntity s
            join s.recipient u
            where s.id = :shareId and s.fileId = :fileId
            """)
    Optional<FileShareResponse> findResponse(@Param("shareId") UUID shareId, @Param("fileId") UUID fileId);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Transactional
    @Query("""
            update FileShareEntity s set s.permission = :permission
            where s.id = :shareId and s.fileId = :fileId
            """)
    int updatePermission(@Param("shareId") UUID shareId, @Param("fileId") UUID fileId,
                         @Param("permission") SharePermission permission);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Transactional
    @Query("delete from FileShareEntity s where s.id = :shareId and s.fileId = :fileId")
    int deleteByIdAndFileId(@Param("shareId") UUID shareId, @Param("fileId") UUID fileId);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Transactional
    @Query("delete from FileShareEntity s where s.fileId = :fileId")
    int deleteAllForFile(@Param("fileId") UUID fileId);

    default FileShareRecord create(FileShareRecord share) {
        return saveAndFlush(new FileShareEntity(share)).snapshot();
    }

    default Optional<FileShareRecord> findShare(UUID fileId, UUID recipientUserId) {
        return findByFileIdAndRecipientUserId(fileId, recipientUserId).map(FileShareEntity::snapshot);
    }
}
