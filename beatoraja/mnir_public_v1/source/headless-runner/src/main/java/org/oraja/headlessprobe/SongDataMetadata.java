package org.oraja.headlessprobe;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;

public final class SongDataMetadata {
    private SongDataMetadata() {
    }

    public static Metadata findBySha256(Path beatorajaHome, String sha256) {
        Metadata metadata = new Metadata();
        if (sha256 == null || sha256.isEmpty()) {
            metadata.source = "songdata_db_skipped_no_sha256";
            return metadata;
        }
        Path db = beatorajaHome == null ? null : beatorajaHome.resolve("songdata.db");
        if (db == null || !Files.exists(db)) {
            metadata.source = "songdata_db_missing";
            metadata.error = db == null ? "" : db.toString();
            return metadata;
        }
        try {
            Class.forName("org.sqlite.JDBC");
            try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + db.toAbsolutePath());
                 PreparedStatement statement = connection.prepareStatement(
                         "select title, subtitle, genre, artist, path from song where sha256 = ? limit 1")) {
                statement.setString(1, sha256);
                try (ResultSet row = statement.executeQuery()) {
                    if (!row.next()) {
                        metadata.source = "songdata_db_not_found";
                        return metadata;
                    }
                    metadata.found = true;
                    metadata.source = "songdata_db_sha256";
                    metadata.title = TextEncodingGuard.sanitize(nullToEmpty(row.getString("title")));
                    metadata.subtitle = TextEncodingGuard.sanitize(nullToEmpty(row.getString("subtitle")));
                    metadata.genre = TextEncodingGuard.sanitize(nullToEmpty(row.getString("genre")));
                    metadata.artist = TextEncodingGuard.sanitize(nullToEmpty(row.getString("artist")));
                    metadata.path = TextEncodingGuard.sanitize(nullToEmpty(row.getString("path")));
                }
            }
        } catch (Throwable t) {
            metadata.source = "songdata_db_error";
            metadata.error = t.getClass().getName() + ": " + nullToEmpty(t.getMessage());
        }
        return metadata;
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

    public static final class Metadata {
        public boolean found;
        public String source = "";
        public String error = "";
        public String title = "";
        public String subtitle = "";
        public String genre = "";
        public String artist = "";
        public String path = "";

        public String fullTitle() {
            if (subtitle == null || subtitle.isEmpty()) {
                return title == null ? "" : title;
            }
            if (title == null || title.isEmpty()) {
                return subtitle;
            }
            return title + " " + subtitle;
        }
    }
}
