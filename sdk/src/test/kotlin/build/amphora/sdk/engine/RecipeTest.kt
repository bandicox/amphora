package build.amphora.sdk.engine

import build.amphora.core.RecipeException
import build.amphora.sdk.internal.AmphoraJson
import build.amphora.sdk.settings.SettingsCatalog
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class RecipeTest {
    private val shaA = "a".repeat(64)
    private val shaB = "b".repeat(64)

    @Test
    fun `parses a recipe with components by their serial names and fixes`() {
        val recipe = decode(
            """
            {
              "target": "android-arm64-bionic",
              "id": "test-1",
              "fixesSeq": 2,
              "runtime": {
                "name": "amphora-wine-test",
                "url": "https://example.invalid/amphora-wine-test.tar.xz",
                "sha256": "$shaA",
                "size": 10,
                "files": 2,
                "bytes": 30
              },
              "components": ["wine", "fex", "dxvk", "vkd3d", "mesa", "opengl", "audio", "media"],
              "fixes": [
                {
                  "match": { "exeName": "Game.exe" },
                  "values": { "display.resolution": "1920x1080" },
                  "reason": "needs 1080p",
                  "source": "test run"
                }
              ]
            }
            """,
        )

        assertEquals("test-1", recipe.id)
        assertEquals(2, recipe.fixesSeq)
        assertEquals(
            RuntimeArtifact(
                name = "amphora-wine-test",
                url = "https://example.invalid/amphora-wine-test.tar.xz",
                sha256 = shaA,
                size = 10,
                files = 2,
                bytes = 30,
            ),
            recipe.runtime,
        )
        assertEquals("amphora-wine-test.tar.xz", recipe.runtime.archiveName)
        assertEquals(
            setOf(
                Component.Wine,
                Component.Fex,
                Component.Dxvk,
                Component.Vkd3d,
                Component.Mesa,
                Component.OpenGl,
                Component.Audio,
                Component.Media,
            ),
            recipe.components,
        )
        val fix = recipe.fixes.single()
        assertEquals(FixMatch(exeName = "Game.exe"), fix.match)
        assertNull(fix.match.exeSha256)
        assertNull(fix.match.steamAppId)
        assertEquals(mapOf("display.resolution" to "1920x1080"), fix.values)
    }

    @Test
    fun `fixes default to none and unknown top-level keys or mismatched targets are rejected`() {
        val recipe = decode(
            """
            {
              "target": "android-arm64-bionic",
              "id": "x",
              "runtime": { "name": "n", "url": "https://example.invalid/n.tar.xz", "sha256": "$shaA", "size": 1, "files": 1, "bytes": 1 },
              "components": ["wine"]
            }
            """,
        )
        assertEquals(emptyList<GameFix>(), recipe.fixes)
        assertEquals(setOf(Component.Wine), recipe.components)
        assertNull("a recipe without mono offers none", recipe.mono)

        // Unknown top-level key rejected (M4: deny_unknown_fields catches typos like "fixs")
        assertThrows(RecipeException::class.java) {
            decode(
                """
                {
                  "target": "android-arm64-bionic",
                  "id": "x",
                  "fixs": [],
                  "runtime": { "name": "n", "url": "https://example.invalid/n.tar.xz", "sha256": "$shaA", "size": 1, "files": 1, "bytes": 1 },
                  "components": ["wine"]
                }
                """,
            )
        }
        // macOS recipe rejected on Android host (M4)
        assertThrows(RecipeException::class.java) {
            decode(
                """
                {
                  "target": "macos-arm64-darwin",
                  "id": "x",
                  "runtime": { "name": "n", "url": "https://example.invalid/n.tar.xz", "sha256": "$shaA", "size": 1, "files": 1, "bytes": 1 },
                  "components": ["wine"]
                }
                """,
            )
        }
    }

    @Test
    fun `parses an optional Wine Mono add-on`() {
        val recipe = decode(
            """
            {
              "target": "android-arm64-bionic",
              "id": "x", "components": ["wine"],
              "runtime": { "name": "n", "url": "https://example.invalid/n.tar.xz", "sha256": "$shaA", "size": 1, "files": 1, "bytes": 1 },
              "mono": {
                "name": "wine-mono", "version": "1.2.3", "url": "https://example.invalid/m.tar.xz",
                "sha256": "$shaB", "size": 10, "files": 2, "bytes": 30
              }
            }
            """,
        )
        assertEquals(
            AddonArtifact("wine-mono", "1.2.3", "https://example.invalid/m.tar.xz", shaB, 10, 2, 30),
            recipe.mono,
        )
        assertEquals("wine-mono-1.2.3", recipe.mono!!.root)
    }

    @Test
    fun `missing fields and unknown components are errors`() {
        assertThrows(RecipeException::class.java) {
            decode("""{ "target": "android-arm64-bionic", "id": "x", "components": ["wine"] }""")
        }
        assertThrows(RecipeException::class.java) {
            decode(
                """
                {
                  "id": "x", "components": ["wine"],
                  "runtime": { "name": "n", "url": "https://example.invalid/n.tar.xz", "sha256": "$shaA", "size": 1, "files": 1, "bytes": 1 }
                }
                """,
            )
        }
        assertThrows(RecipeException::class.java) {
            decode(
                """
                {
                  "target": "android-arm64-bionic",
                  "id": "x", "components": ["dosbox"],
                  "runtime": { "name": "n", "url": "https://example.invalid/n.tar.xz", "sha256": "$shaA", "size": 1, "files": 1, "bytes": 1 }
                }
                """,
            )
        }
    }

    @Test
    fun `a recipe survives an encode and decode round trip`() {
        val recipe =
            Recipe(
                id = "round-trip",
                runtime = RuntimeArtifact("n", "https://example.invalid/n.tar.xz", "ab".repeat(32), 1, 2, 3),
                components = setOf(Component.Wine, Component.Fex),
                fixes =
                listOf(
                    GameFix(FixMatch(steamAppId = 70), mapOf("wine.locale" to "ja_JP"), "reason", "source"),
                ),
            )
        assertEquals(recipe, decode(AmphoraJson.encodeToString(Recipe.serializer(), recipe)))
    }

    @Test
    fun `the shipped recipe pins a complete runtime`() {
        val recipe = shippedRecipe()
        assertTrue(recipe.id.isNotBlank())
        assertTrue(Component.Wine in recipe.components)

        val runtime = recipe.runtime
        assertTrue(runtime.sha256, Regex("[0-9a-f]{64}").matches(runtime.sha256))
        assertTrue(runtime.url, runtime.url.startsWith("https://"))
        assertTrue(runtime.url, runtime.url.endsWith("/${runtime.archiveName}"))
        assertTrue(runtime.size > 0)
        assertTrue(runtime.files > 0)
        assertTrue(runtime.bytes > 0)
    }

    @Test
    fun `the shipped recipe pins WineHQ's Wine Mono that Wine expects, outside the runtime`() {
        val mono = checkNotNull(shippedRecipe().mono)
        // wine dlls/mscoree/mscoree_private.h WINE_MONO_VERSION and dlls/appwiz.cpl/addons.c MONO_VERSION.
        assertEquals("wine-mono", mono.name)
        assertEquals("10.4.1", mono.version)
        assertEquals("https://dl.winehq.org/wine/wine-mono/10.4.1/wine-mono-10.4.1-x86.tar.xz", mono.url)
        assertEquals("a16606ef0724202e6a6848ece6e0cbba64d11e2f11aefe744af1d93c6d9f99bb", mono.sha256)
        assertEquals(39_590_692L, mono.size)
        assertEquals(2921, mono.files)
        assertEquals(236_185_939L, mono.bytes)
    }

    @Test
    fun `fixes in the shipped recipe name per-game settings or valid actions`() {
        for (rule in shippedRecipe().fixes) {
            val match = rule.match
            assertTrue(
                "a fix must match something: $rule",
                match.exeSha256 != null || match.exeName != null || match.steamAppId != null,
            )
            assertTrue("a fix needs values or declarative actions: $rule", rule.values.isNotEmpty() || rule.hasActions)
            assertTrue("a fix needs a reason: $rule", rule.reason.isNotBlank())
            assertTrue("a fix needs a verification source: $rule", rule.source.isNotBlank())
            for ((id, value) in rule.values) {
                val spec = SettingsCatalog[id]
                checkNotNull(spec) { "fix names unknown setting $id" }
                assertTrue("$id is not a per-game setting", spec.scope.game)
                assertNull("$id=$value", spec.type.validate(value))
            }
        }
    }

    @Test
    fun `fixes directory stays in sync with the shipped recipe`() {
        val dir = listOf("../fixes", "fixes").map(::File).first { it.isDirectory }
        val fromDir =
            dir.listFiles { f -> f.isFile && f.extension == "json" }
                .orEmpty()
                .sortedBy { it.name }
                .map { AmphoraJson.decodeFromString(GameFix.serializer(), it.readText()) }
        assertEquals(
            "Run `python3 tools/sync-fixes.py --sync` after editing fixes/*.json",
            fromDir,
            shippedRecipe().fixes,
        )
    }

    private fun decode(json: String): Recipe = Recipe.parse(json.trimIndent())

    private fun shippedRecipeText(): String {
        // Unit tests run in the module directory; fall back to the repository root.
        val file =
            listOf("src/main/assets/amphora/recipe.json", "sdk/src/main/assets/amphora/recipe.json")
                .map(::File)
                .first { it.isFile }
        return file.readText()
    }

    private fun shippedRecipe(): Recipe = decode(shippedRecipeText())
}
