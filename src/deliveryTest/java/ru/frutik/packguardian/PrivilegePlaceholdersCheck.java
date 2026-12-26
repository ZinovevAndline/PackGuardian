package ru.frutik.packguardian;

import java.util.Map;

/** Checks named placeholders and compatibility with existing privilege resolution. */
public final class PrivilegePlaceholdersCheck {
    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    public static void main(String[] args) {
        var settings = new PrivilegeExpansion.Settings(Map.of("media", "\uEA14", "owner", "\uEA10",
                "prefix", "reserved"), "privilege", true, "fallback");
        var expansion = new PrivilegeExpansion(settings, "test");
        require("\uEA14".equals(expansion.onRequest(null, "media")), "named badge without player");
        require("\uEA10".equals(expansion.onRequest(null, "OWNER")), "case insensitive name");
        require(expansion.onRequest(null, "missing") == null, "unknown name");
        require("fallback".equals(expansion.onRequest(null, "prefix")), "reserved player placeholder");
        require(expansion.getPlaceholders().contains("%packguardian_media%"), "listed named placeholder");
        require("\uEA14".equals(PrivilegeExpansion.privilege(settings, "MEDIA", "meta", "prefix")), "group priority");
        require("meta".equals(PrivilegeExpansion.privilege(settings, "other", "meta", "prefix")), "meta fallback");
        expansion.configure(new PrivilegeExpansion.Settings(Map.of("media", "new"), "", false, ""));
        require("new".equals(expansion.onRequest(null, "media")), "reload named value");
        require(expansion.onRequest(null, "owner") == null, "removed name after reload");
        System.out.println("Privilege placeholder checks passed.");
    }
}
