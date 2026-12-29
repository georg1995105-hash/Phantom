package xyz.wraithnet.phantom.data

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class PhantomBackupTest {
    private fun subscription(id: String, source: String) = JSONObject()
        .put("id", id)
        .put("title", "Subscription $id")
        .put("source", source)
        .put("servers", JSONArray().put(JSONObject()
            .put("id", "node-$id")
            .put("name", "Test")
            .put("scheme", "vless")
            .put("raw", "vless://secret@example.org:443")))

    @Test fun roundtripKeepsFullSubscriptionAndSelectedApps() {
        val input = JSONArray().put(subscription("one", "https://example.org/link"))
        val preferences = JSONObject()
            .put("theme", "FOREST")
            .put("keep_active", true)
            .put(LanRouting.PREF_KEY, true)
            .put("app_route_mode", "only")
            .put("app_route_packages", JSONArray()
                .put("com.openai.chatgpt").put("org.mozilla.firefox"))
        val json = PhantomBackup.encode(input.toString(), preferences, "device-123")
        val snapshot = PhantomBackup.parse(json)
        assertEquals(1, snapshot.count)
        assertEquals("device-123", snapshot.deviceId)
        assertEquals("FOREST", snapshot.settings.getString("theme"))
        assertTrue(snapshot.settings.getBoolean(LanRouting.PREF_KEY))
        assertEquals(2, snapshot.settings.getJSONArray("app_route_packages").length())
        assertTrue(snapshot.subscriptions.getJSONObject(0).getJSONArray("servers")
            .getJSONObject(0).getString("raw").contains("secret"))
    }

    @Test fun mergesWithoutDeletingUnrelatedSubscriptions() {
        val current = JSONArray().put(subscription("one", "https://example.org/one"))
        val imported = JSONArray().put(subscription("two", "https://example.org/two"))
        val merged = PhantomBackup.merge(current, imported)
        assertEquals(2, merged.length())
        assertEquals("one", merged.getJSONObject(0).getString("id"))
        assertEquals("two", merged.getJSONObject(1).getString("id"))
    }

    @Test fun sameSubscriptionIsUpdatedNotDuplicated() {
        val source = "https://example.org/sub"
        val current = JSONArray().put(subscription("one", source))
        val imported = JSONArray().put(subscription("two", source))
        val merged = PhantomBackup.merge(current, imported)
        assertEquals(1, merged.length())
        assertEquals("two", merged.getJSONObject(0).getString("id"))
    }

    @Test fun mergeRejectsAmbiguousOwnersAndDuplicatesInEitherOrder() {
        val a = subscription("a", "https://example.org/a")
        val b = subscription("b", "https://example.org/b")
        val crossed = subscription("b", " https://example.org/a ")
        for (local in listOf(listOf(a, b), listOf(b, a))) {
            assertThrows(IllegalArgumentException::class.java) {
                PhantomBackup.merge(JSONArray(local), JSONArray().put(crossed))
            }
            // Both new rows target the same original, by source and by ID.
            assertThrows(IllegalArgumentException::class.java) {
                PhantomBackup.merge(JSONArray().put(crossed), JSONArray(local))
            }
        }
        for (row in listOf(a, b)) {
            assertThrows(IllegalArgumentException::class.java) {
                PhantomBackup.merge(JSONArray(), JSONArray().put(row).put(crossed))
            }
        }
    }

    @Test fun blankSourcesAreNotIdentitiesAndExactReplacementsKeepTheirSlot() {
        val a = subscription("a", "")
        val b = subscription("b", " ")
        val c = subscription("c", "https://example.org/c")
        val update = subscription("c", "https://example.org/c").put("title", "Updated")
        val result = PhantomBackup.merge(JSONArray().put(a).put(c), JSONArray().put(b).put(update))
        assertEquals(3, result.length())
        assertEquals("a", result.getJSONObject(0).getString("id"))
        assertEquals("Updated", result.getJSONObject(1).getString("title"))
        assertEquals("b", result.getJSONObject(2).getString("id"))
    }

    @Test fun rejectsWrongFormatAndMalformedProfiles() {
        assertThrows(IllegalArgumentException::class.java) {
            PhantomBackup.parse("""{"format":"something-else","version":1,"settings":{},"subscriptions":[]}""")
        }
        assertThrows(IllegalArgumentException::class.java) {
            PhantomBackup.encode(
                JSONArray().put(JSONObject().put("id","id").put("title","Missing servers")
                    .put("source","")).toString(), JSONObject(), null)
        }
        assertThrows(IllegalArgumentException::class.java) {
            PhantomBackup.parse("x".repeat(PhantomBackup.MAX_SIZE + 1))
        }
    }

    @Test fun acceptsV1AndPreservesNewSettingsAndRawProfilesInV2() {
        val input = JSONArray().put(subscription("one", "https://example.org/link"))
        val settings = JSONObject().put("ping_timeout_seconds", 8)
            .put("auto_tuic_ping", true).put("beta_apk_updates", true)
            .put("subscription_server_expanded_v1:one", false)
        val root = JSONObject(PhantomBackup.encode(input.toString(), settings, "device-123"))
        val v2 = PhantomBackup.parse(root.toString())
        assertEquals(2, v2.version)
        assertEquals(1, v2.serverCount)
        assertEquals(8, v2.settings.getInt("ping_timeout_seconds"))
        assertFalse(v2.settings.getBoolean("subscription_server_expanded_v1:one"))
        assertEquals(1, PhantomBackup.parse(root.put("version", 1).toString()).version)
    }

    @Test fun rejectsEmptyServerListsInsteadOfErasingProfiles() {
        val input = JSONArray().put(subscription("one", "https://example.org/link")
            .put("servers", JSONArray()))
        assertThrows(IllegalArgumentException::class.java) {
            PhantomBackup.encode(input.toString(), JSONObject(), null)
        }
    }

    @Test fun rejectsUnexpectedSettingsTypes() {
        val prefs = JSONObject().put("app_route_packages", "not an array")
        assertThrows(IllegalArgumentException::class.java) {
            PhantomBackup.encode("[]", prefs, null)
        }
    }

    @Test fun serverIdsMustBeUniqueOnlyWithinTheirOwner() {
        val first = subscription("first", "https://example.org/a")
        val second = subscription("second", "https://example.org/b")
        val duplicate = second.getJSONArray("servers").getJSONObject(0).put("id", "node-first")
        val both = JSONArray().put(first).put(second)
        PhantomBackup.verifySubscriptions(both)
        first.getJSONArray("servers").put(duplicate)
        assertTrue(runCatching { PhantomBackup.verifySubscriptions(both) }.isFailure)
    }
}
