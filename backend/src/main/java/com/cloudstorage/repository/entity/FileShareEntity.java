package com.cloudstorage.repository.entity;

import com.cloudstorage.model.FileShareRecord;
import com.cloudstorage.model.SharePermission;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;
import java.time.OffsetDateTime;
import java.util.UUID;
import org.hibernate.annotations.Generated;

@Entity
@Table(name = "file_shares")
public class FileShareEntity extends AssignedIdEntity {
    @Column(name = "file_id", nullable = false)
    private UUID fileId;

    @Column(name = "recipient_user_id", nullable = false)
    private UUID recipientUserId;

    @Enumerated(EnumType.STRING)
    @Column(name = "permission", length = 20, nullable = false)
    private SharePermission permission;

    @Generated
    @Column(name = "created_at", insertable = false, nullable = false)
    private OffsetDateTime createdAt;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "file_id", insertable = false, updatable = false)
    private FileEntity file;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "recipient_user_id", insertable = false, updatable = false)
    private UserEntity recipient;

    protected FileShareEntity() {
    }

    public FileShareEntity(FileShareRecord source) {
        id = source.id();
        fileId = source.fileId();
        recipientUserId = source.recipientUserId();
        permission = source.permission();
    }

    public SharePermission permission() {
        return permission;
    }

    public FileShareRecord snapshot() {
        return new FileShareRecord(id, fileId, recipientUserId, permission, createdAt);
    }
}
