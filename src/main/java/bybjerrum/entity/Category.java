package bybjerrum.entity;

import jakarta.persistence.Entity;
import jakarta.persistence.Column;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;

import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import lombok.ToString;
import org.hibernate.annotations.ColumnDefault;

import java.util.Map;

@Setter
@Getter
@ToString
@NoArgsConstructor

@Entity
public class Category {
    private static final Map<String, String> BUILTIN_ICONS = Map.ofEntries(
            Map.entry("90'erne", "90s"), Map.entry("Bornholm", "bornholm"),
            Map.entry("Danmark", "denmark"), Map.entry("Film og tv", "film-tv"),
            Map.entry("Gaming", "gaming"), Map.entry("Geografi", "geography"),
            Map.entry("Historie", "history"), Map.entry("Natur", "nature"),
            Map.entry("Politik", "politics"), Map.entry("Programmering", "programming"),
            Map.entry("Sprog", "language"), Map.entry("Teknologi", "technology"),
            Map.entry("Underholdning", "entertainment"), Map.entry("Videnskab", "science"),
            Map.entry("Warcraft", "warcraft"));

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;
    private String name;

    @Column(nullable = false)
    @ColumnDefault("true")
    private boolean active = true;

    @Column(name = "icon_key", nullable = false, length = 64)
    @ColumnDefault("'default'")
    private String iconKey = "default";

    public Category(String name) {
        this.name = name;
        this.iconKey = BUILTIN_ICONS.getOrDefault(name, "default");
    }

    public static boolean isBuiltinIcon(String key) {
        return "default".equals(key) || BUILTIN_ICONS.containsValue(key);
    }
}
