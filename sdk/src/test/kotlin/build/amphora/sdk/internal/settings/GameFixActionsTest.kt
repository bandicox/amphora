package build.amphora.sdk.internal.settings

import build.amphora.sdk.engine.FixExeRewrite
import build.amphora.sdk.engine.FixIniPatch
import build.amphora.sdk.engine.FixMatch
import build.amphora.sdk.engine.GameFix
import build.amphora.sdk.engine.Recipe
import build.amphora.sdk.internal.AmphoraJson
import build.amphora.sdk.session.RegistryHive
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class GameFixActionsTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `recipe parser decodes declarative action fields directly on GameFix`() {
        val raw =
            """
            {
              "target": "android-arm64-bionic",
              "id": "test-actions",
              "runtime": {
                "name": "amphora-wine-test",
                "url": "https://example.invalid/amphora-wine-test.tar.xz",
                "sha256": "${"a".repeat(64)}",
                "size": 10,
                "files": 1,
                "bytes": 10
              },
              "components": ["wine"],
              "fixes": [
                {
                  "match": { "steamAppId": 250900 },
                  "values": {},
                  "registry": [
                    { "hive": "HKCU", "keyPath": "Software\\Nicalis\\Isaac", "valueName": "VSync", "dwordValue": 0 }
                  ],
                  "iniPatches": [
                    { "path": "users:Documents/My Games/Isaac/options.ini", "section": "Options", "key": "Fullscreen", "value": "1" }
                  ],
                  "exeRewrite": { "from": "Launcher.exe", "to": "Binaries/Game.exe" },
                  "addons": ["d3dcompiler_47"],
                  "reason": "Test declarative actions",
                  "source": "unit test"
                }
              ]
            }
            """.trimIndent()

        val recipe = Recipe.parse(raw)
        assertEquals(1, recipe.fixes.size)
        val fix = recipe.fixes.single()
        assertEquals(emptyMap<String, String>(), fix.values)
        assertTrue(fix.hasActions)
        assertEquals(1, fix.registry.size)
        assertEquals(RegistryHive.HKCU, fix.registry.single().hive)
        assertEquals(0, fix.registry.single().dwordValue)
        assertEquals(1, fix.iniPatches.size)
        assertEquals(FixExeRewrite("Launcher.exe", "Binaries/Game.exe"), fix.exeRewrite)
        assertEquals(listOf("d3dcompiler_47"), fix.addons)
    }

    @Test
    fun `applyIniPatches preserves comments and CRLF and honors onlyIfMissing`() {
        val gameDir = tmp.newFolder("game")
        val prefixDir = tmp.newFolder("prefix")
        val iniFile = File(gameDir, "Config/game.ini").apply {
            parentFile!!.mkdirs()
            writeText("; existing comment\r\n[Render]\r\nWidth=1280\r\nFullscreen=0\r\n")
        }

        val patches =
            listOf(
                // Key already exists and onlyIfMissing = true -> untouched
                FixIniPatch("game:Config/game.ini", "Render", "Fullscreen", "1", onlyIfMissing = true),
                // Missing key in existing section -> appended inside [Render]
                FixIniPatch("game:Config/game.ini", "Render", "VSync", "0", onlyIfMissing = true),
                // Missing section -> appended at end
                FixIniPatch("game:Config/game.ini", "Audio", "Driver", "aaudio", onlyIfMissing = true),
                // Traversal attempt -> rejected with warning
                FixIniPatch("game:../escape.ini", "Bad", "K", "V"),
            )

        val (applied, warnings) = GameFixActions.applyIniPatches(gameDir, prefixDir, patches)
        assertEquals(2, applied)
        assertEquals(1, warnings.size)
        assertTrue(warnings.single().contains("unsafe INI patch path"))

        val content = iniFile.readText()
        assertEquals(
            "; existing comment\r\n[Render]\r\nWidth=1280\r\nFullscreen=0\r\nVSync=0\r\n\r\n[Audio]\r\nDriver=aaudio\r\n",
            content,
        )

        // Force overwrite when onlyIfMissing = false.
        val (applied2, warnings2) =
            GameFixActions.applyIniPatches(
                gameDir,
                prefixDir,
                listOf(FixIniPatch("game:Config/game.ini", "render", "fullscreen", "1", onlyIfMissing = false)),
            )
        assertEquals(1, applied2)
        assertTrue(warnings2.isEmpty())
        assertTrue(iniFile.readText().contains("fullscreen=1\r\n"))
    }

    @Test
    fun `resolveExeRewrite rewrites matching launcher when target exists and blocks traversal`() {
        val gameDir = tmp.newFolder("game2")
        val launcher = File(gameDir, "Launcher.exe").apply { writeText("MZ") }
        val realGame = File(gameDir, "Binaries/Win64/Game.exe").apply {
            parentFile!!.mkdirs()
            writeText("MZ")
        }
        val outside = File(tmp.root, "Evil.exe").apply { writeText("MZ") }

        val validRule =
            GameFix(
                match = FixMatch(steamAppId = 100),
                exeRewrite = FixExeRewrite("launcher.exe", "Binaries/Win64/Game.exe"),
                reason = "Skip broken launcher",
                source = "test",
            )
        val resolved = GameFixActions.resolveExeRewrite(launcher, listOf(validRule))
        assertEquals(realGame.canonicalFile, resolved?.first)
        val nested = File(gameDir, "launcher/Launcher.exe").apply {
            parentFile!!.mkdirs()
            writeText("MZ")
        }
        val crossDir = validRule.copy(exeRewrite = FixExeRewrite("launcher/Launcher.exe", "Binaries/Win64/Game.exe"))
        assertEquals(realGame.canonicalFile, GameFixActions.resolveExeRewrite(nested, listOf(crossDir), gameDir)?.first)
        assertNull(GameFixActions.resolveExeRewrite(launcher, listOf(crossDir), gameDir))

        // Missing target does not rewrite.
        val missingRule =
            GameFix(
                match = FixMatch(steamAppId = 100),
                exeRewrite = FixExeRewrite("Launcher.exe", "Binaries/DoesNotExist.exe"),
                reason = "Missing",
                source = "test",
            )
        assertNull(GameFixActions.resolveExeRewrite(launcher, listOf(missingRule)))

        // Traversal is rejected.
        val evilRule =
            GameFix(
                match = FixMatch(steamAppId = 100),
                exeRewrite = FixExeRewrite("Launcher.exe", "../${outside.name}"),
                reason = "Traversal",
                source = "test",
            )
        assertNull(GameFixActions.resolveExeRewrite(launcher, listOf(evilRule)))
    }
}
