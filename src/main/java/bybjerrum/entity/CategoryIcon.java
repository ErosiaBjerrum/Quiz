package bybjerrum.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.util.UUID;

@Entity
@Table(name = "category_icon")
@Getter
@NoArgsConstructor
public class CategoryIcon {
    @Id
    private UUID id;

    @Column(nullable = false, length = 255)
    private String name;

    @Column(nullable = false, columnDefinition = "bytea")
    private byte[] content;

    public CategoryIcon(String name, byte[] content) {
        this.id = UUID.randomUUID();
        this.name = name;
        this.content = content;
    }
}
