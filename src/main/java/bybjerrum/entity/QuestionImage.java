package bybjerrum.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.UUID;

@Entity
@Table(name = "question_image")
@Getter
@NoArgsConstructor
public class QuestionImage {
    @Id
    private UUID id;

    @Column(nullable = false, length = 10)
    private String mediaType;

    @Column(nullable = false, columnDefinition = "bytea")
    private byte[] content;

    public QuestionImage(String mediaType, byte[] content) {
        this.id = UUID.randomUUID();
        this.mediaType = mediaType;
        this.content = content;
    }

    public String contentHash() {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
