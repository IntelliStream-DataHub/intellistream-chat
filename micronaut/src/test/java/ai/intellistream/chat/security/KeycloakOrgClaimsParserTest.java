/*
 * Copyright 2026 IntelliStream AS
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package ai.intellistream.chat.security;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class KeycloakOrgClaimsParserTest {

    private static final String ACME_ID = "10000000-0000-4000-8000-000000000001";
    private static final String GLOBEX_ID = "10000000-0000-4000-8000-000000000002";

    @Test
    void returnsEmptyForZeroOrganizations() {
        var parser = new KeycloakOrgClaimsParser();

        assertThat(parser.parse(null)).isEmpty();
        assertThat(parser.parse(Map.of())).isEmpty();
        assertThat(parser.parse(Map.of("sub", "u-outsider"))).isEmpty();
        assertThat(parser.parse(Map.of("organization", Map.of()))).isEmpty();
        assertThat(KeycloakOrgClaimsParser.parseOrganizationClaim(null)).isEmpty();
    }

    @Test
    void parsesSingleOrganizationMemberAndAdmin() {
        var parser = new KeycloakOrgClaimsParser();

        var bobClaims = Map.<String, Object>of(
                "sub", "u-bob",
                "organization", Map.of(
                        "acme", Map.of(
                                "id", ACME_ID,
                                "groups", List.of("/members"))));
        var bobOrgs = parser.parse(bobClaims);
        assertThat(bobOrgs).containsExactly(
                new KeycloakOrgMembership(ACME_ID, "acme", List.of("/members")));
        assertThat(parser.isOrgAdmin(bobOrgs.getFirst())).isFalse();

        var carolClaims = Map.<String, Object>of(
                "sub", "u-carol",
                "organization", Map.of(
                        "globex", Map.of(
                                "id", GLOBEX_ID,
                                "groups", List.of("/workspace-admins"))));
        var carolOrgs = parser.parse(carolClaims);
        assertThat(carolOrgs).containsExactly(
                new KeycloakOrgMembership(GLOBEX_ID, "globex", List.of("/workspace-admins")));
        assertThat(parser.isOrgAdmin(carolOrgs.getFirst())).isTrue();
    }

    @Test
    void parsesMultiOrgUserWithPerOrganizationAdminIsolation() {
        var parser = new KeycloakOrgClaimsParser("/workspace-admins");
        var orgMap = new LinkedHashMap<String, Object>();
        orgMap.put("acme", Map.of("id", ACME_ID, "groups", List.of("/workspace-admins")));
        orgMap.put("globex", Map.of("id", GLOBEX_ID, "groups", List.of("/members", "/Engineering/Backend")));

        var orgs = parser.parse(Map.of("organization", orgMap));

        assertThat(orgs).hasSize(2);
        var acme = orgs.get(0);
        var globex = orgs.get(1);
        assertThat(acme.keycloakOrgId()).isEqualTo(ACME_ID);
        assertThat(acme.alias()).isEqualTo("acme");
        assertThat(parser.isOrgAdmin(acme)).isTrue();
        assertThat(acme.isAdmin("workspace-admins")).isTrue();
        assertThat(acme.isAdmin("/workspace-admins/")).isTrue();

        assertThat(globex.keycloakOrgId()).isEqualTo(GLOBEX_ID);
        assertThat(globex.alias()).isEqualTo("globex");
        assertThat(globex.groups()).containsExactly("/members", "/Engineering/Backend");
        assertThat(parser.isOrgAdmin(globex)).isFalse();
    }

    @Test
    void supportsCustomAdminGroupAndNormalizesGroupPaths() {
        var parser = new KeycloakOrgClaimsParser("org-owners/");
        assertThat(parser.orgAdminGroup()).isEqualTo("/org-owners");

        var orgs = parser.parse(Map.of(
                "organization", Map.of(
                        "Acme", Map.of(
                                "id", ACME_ID,
                                "groups", List.of(" org-owners ", "//org-owners/", "/members")))));

        assertThat(orgs).hasSize(1);
        assertThat(orgs.getFirst().alias()).isEqualTo("acme");
        assertThat(orgs.getFirst().groups()).containsExactly("/org-owners", "/members");
        assertThat(parser.isOrgAdmin(orgs.getFirst())).isTrue();
    }

    @Test
    void handlesJsonStringEncodedOrganizationClaimAndGroups() {
        var parser = new KeycloakOrgClaimsParser();
        String jsonClaim = """
                {
                  "acme": {
                    "id": "10000000-0000-4000-8000-000000000001",
                    "groups": ["/workspace-admins"]
                  }
                }
                """;

        var orgs = parser.parse(Map.of("organization", jsonClaim));
        assertThat(orgs).containsExactly(
                new KeycloakOrgMembership(ACME_ID, "acme", List.of("/workspace-admins")));
        assertThat(parser.isOrgAdmin(orgs.getFirst())).isTrue();

        // Single-group string or JSON-array string inside groups field
        var stringGroups = parser.parse(Map.of(
                "organization", Map.of(
                        "acme", Map.of("id", ACME_ID, "groups", "[\"/workspace-admins\", \"/members\"]"))));
        assertThat(stringGroups.getFirst().groups()).containsExactly("/workspace-admins", "/members");

        var singleGroup = parser.parse(Map.of(
                "organization", Map.of(
                        "acme", Map.of("id", ACME_ID, "groups", "workspace-admins"))));
        assertThat(singleGroup.getFirst().groups()).containsExactly("/workspace-admins");
    }

    @Test
    void failsClosedOnAliasOnlyCollectionsDisabledOrMalformedEntries() {
        var parser = new KeycloakOrgClaimsParser();

        // Alias-only list (misconfigured Keycloak without addOrganizationId=true) must fail closed
        assertThat(parser.parse(Map.of("organization", List.of("acme", "globex")))).isEmpty();
        // Malformed JSON string must fail closed
        assertThat(parser.parse(Map.of("organization", "{not-json"))).isEmpty();
        assertThat(parser.parse(Map.of("organization", 42))).isEmpty();

        // Mixed map: invalid/disabled entries are skipped while valid sibling survives
        var mixed = new LinkedHashMap<String, Object>();
        mixed.put("missing-id", Map.of("groups", List.of("/workspace-admins")));
        mixed.put("blank-id", Map.of("id", "   ", "groups", List.of("/workspace-admins")));
        mixed.put("disabled-org", Map.of("id", "10000000-0000-4000-8000-000000000099", "enabled", false,
                "groups", List.of("/workspace-admins")));
        mixed.put("disabled-str", Map.of("id", "10000000-0000-4000-8000-000000000098", "enabled", "false"));
        mixed.put("../traversal", Map.of("id", "10000000-0000-4000-8000-000000000097"));
        mixed.put("non-object", "bad-payload");
        mixed.put("acme", Map.of("id", ACME_ID));

        var parsed = parser.parse(Map.of("organization", mixed));
        assertThat(parsed).containsExactly(
                new KeycloakOrgMembership(ACME_ID, "acme", List.of()));
        assertThat(parser.isOrgAdmin(parsed.getFirst())).isFalse();
    }

    @Test
    void keycloakRolesFinderMapsPlatformAdminAndNeverGrantsGlobalTenantAdmin() {
        var finder = new KeycloakRolesFinder();

        assertThat(finder.resolveRoles(null)).isEmpty();
        assertThat(finder.resolveRoles(Map.of())).isEmpty();

        // Legacy ichat-admin and bare admin realm roles MUST NOT grant ROLE_ADMIN
        assertThat(finder.resolveRoles(Map.of("realm_access", Map.of("roles", List.of("ichat-user", "admin", "ichat-admin")))))
                .containsExactly(KeycloakRolesFinder.ROLE_USER)
                .doesNotContain(KeycloakRolesFinder.ROLE_ADMIN, KeycloakRolesFinder.ROLE_PLATFORM_ADMIN);

        // Platform admin maps strictly to ROLE_PLATFORM_ADMIN
        assertThat(finder.resolveRoles(Map.of("realm_access", Map.of("roles", List.of("ichat-user", "ichat-platform-admin")))))
                .containsExactly(KeycloakRolesFinder.ROLE_USER, KeycloakRolesFinder.ROLE_PLATFORM_ADMIN)
                .doesNotContain(KeycloakRolesFinder.ROLE_ADMIN);
    }

    @Test
    void tenantContextAndSummaryExposeExpectedMetadata() {
        var acme = new TenantSummary(1L, "acme", ACME_ID, "Acme Corp", true);
        var globex = new TenantSummary(2L, "globex", GLOBEX_ID, "Globex Inc", false);

        var single = new TenantContext(1L, "acme", ACME_ID, "Acme Corp", true, List.of(acme));
        assertThat(TenantContext.REQUEST_ATTR).isEqualTo("ichat.tenant");
        assertThat(single.hasMultipleTenants()).isFalse();
        assertThat(single.toSummary()).isEqualTo(acme);

        var multi = new TenantContext(1L, "acme", ACME_ID, "Acme Corp", true, List.of(acme, globex));
        assertThat(multi.hasMultipleTenants()).isTrue();
    }

    @Test
    void mergesDuplicateOrgIdGroupsAndKeepsDistinctOrgIdsWithCollidingAliases() {
        var parser = new KeycloakOrgClaimsParser();

        // Same immutable orgId appearing under two keys merges groups deterministically
        var dupIdMap = new LinkedHashMap<String, Object>();
        dupIdMap.put("acme", Map.of("id", ACME_ID, "groups", List.of("/members")));
        dupIdMap.put("acme-alias", Map.of("id", ACME_ID, "groups", List.of("/workspace-admins")));
        var merged = parser.parse(Map.of("organization", dupIdMap));
        assertThat(merged).hasSize(1);
        assertThat(merged.getFirst().keycloakOrgId()).isEqualTo(ACME_ID);
        assertThat(merged.getFirst().alias()).isEqualTo("acme");
        assertThat(merged.getFirst().groups()).containsExactly("/members", "/workspace-admins");
        assertThat(parser.isOrgAdmin(merged.getFirst())).isTrue();

        // Two distinct orgIds whose aliases normalize to the same lowercase string remain distinct
        var collidingAlias = new LinkedHashMap<String, Object>();
        collidingAlias.put("Acme", Map.of("id", ACME_ID, "groups", List.of("/workspace-admins")));
        collidingAlias.put("acme", Map.of("id", GLOBEX_ID, "groups", List.of("/members")));
        var distinct = parser.parse(Map.of("organization", collidingAlias));
        assertThat(distinct).hasSize(2);
        assertThat(distinct.get(0).keycloakOrgId()).isEqualTo(ACME_ID);
        assertThat(distinct.get(1).keycloakOrgId()).isEqualTo(GLOBEX_ID);

        // Benign long or spaced alias is normalized instead of dropping a valid orgId
        String longAlias = "Acme Corp " + "x".repeat(90);
        var sanitized = parser.parse(Map.of(
                "organization", Map.of(longAlias, Map.of("id", ACME_ID, "groups", List.of("/members")))));
        assertThat(sanitized).hasSize(1);
        assertThat(sanitized.getFirst().alias()).hasSize(80).startsWith("acme-corp-");
    }
}
