package com.kaeni.assistant

import com.kaeni.assistant.data.ModelVault
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files

class KaeniDownloadVaultTests {

    private fun spec(bytes: ByteArray): ModelVault.Spec {
        val sha = ModelVault.sha256(ByteArrayInputStream(bytes))
        return ModelVault.Spec(
            id = "test", label = "اختبار",
            internalRel = "models/test.bin", vaultName = "test.bin",
            minBytes = bytes.size.toLong(), maxBytes = bytes.size.toLong(),
            sha256 = sha
        )
    }

    @Test
    fun rangeIgnoredKeepsPartInsteadOfRedownloading() {
        assertEquals(
            ModelVault.RangeDecision.KEEP_PART_AND_FAIL,
            ModelVault.rangeDecision(existing = 500_000_000L, code = 200)
        )
        assertEquals(
            ModelVault.RangeDecision.APPEND,
            ModelVault.rangeDecision(existing = 500_000_000L, code = 206)
        )
        assertEquals(
            ModelVault.RangeDecision.START_FRESH,
            ModelVault.rangeDecision(existing = 0L, code = 200)
        )
    }

    @Test
    fun remainingBytesNeverNegative() {
        assertEquals(486L, ModelVault.remainingBytes(986L, 500L))
        assertEquals(0L, ModelVault.remainingBytes(986L, 1200L))
    }

    @Test
    fun vaultImportRestoresAfterUninstallSimulation() {
        // Simulate: vault folder survives, internal dir wiped.
        val vault = Files.createTempDirectory("vault").toFile()
        val internal = Files.createTempDirectory("internal").toFile()
        val bytes = ByteArray(100_000) { (it % 251).toByte() }
        val spec = spec(bytes)
        val vaultFile = File(vault, spec.vaultName).apply { writeBytes(bytes) }
        val target = File(internal, "test.bin")
        assertFalse(target.exists())
        val copied = ModelVault.copyVerified(spec, target, vaultFile.length()) {
            vaultFile.inputStream()
        }
        assertTrue(copied)
        assertTrue(ModelVault.isValid(spec, target))
        // Second import: already valid, copies nothing.
        val again = ModelVault.copyVerified(spec, target, vaultFile.length()) {
            fail("must not read vault when internal is valid")
            ByteArrayInputStream(ByteArray(0))
        }
        assertFalse(again)
    }

    @Test
    fun corruptVaultCopyNeverReplacesGoodInternal() {
        val internal = Files.createTempDirectory("internal").toFile()
        val good = ByteArray(50_000) { 7 }
        val spec = spec(good)
        val target = File(internal, "test.bin").apply { writeBytes(good) }
        val corrupt = ByteArray(50_000) { 9 }
        // Internal valid: no copy attempted at all.
        assertFalse(
            ModelVault.copyVerified(spec, target, corrupt.size.toLong()) {
                ByteArrayInputStream(corrupt)
            }
        )
        assertTrue(ModelVault.isValid(spec, target))
        // Internal missing + corrupt vault: rejected, no target.
        target.delete()
        try {
            ModelVault.copyVerified(spec, target, corrupt.size.toLong()) {
                ByteArrayInputStream(corrupt)
            }
            fail("corrupt vault copy must be rejected")
        } catch (expected: IllegalStateException) {
        }
        assertFalse(target.exists())
    }

    @Test
    fun exportSkipsAlreadyVaultedValidCopy() {
        val dir = Files.createTempDirectory("export").toFile()
        val bytes = ByteArray(80_000) { (it % 97).toByte() }
        val spec = spec(bytes)
        val source = File(dir, "test.bin").apply { writeBytes(bytes) }
        val out = ByteArrayOutputStream()
        val wrote = ModelVault.exportVerified(
            spec, source,
            vaultBytes = bytes.size.toLong(),
            vaultSha256 = { spec.sha256!! }
        ) { out }
        assertFalse(wrote)
        assertEquals(0, out.size())
        // Missing vault copy: exports.
        val wrote2 = ModelVault.exportVerified(
            spec, source, vaultBytes = null, vaultSha256 = null
        ) { out }
        assertTrue(wrote2)
        assertEquals(bytes.size, out.size())
    }

    @Test
    fun onlyOneDownloadAtATime() = runBlocking {
        val first = async {
            ModelVault.withSingleDownload { delay(300); "first" }
        }
        delay(50)
        try {
            ModelVault.withSingleDownload { "second" }
            fail("second concurrent download must be refused")
        } catch (expected: IllegalStateException) {
        }
        assertEquals("first", first.await())
        // After it finishes, downloads work again (resume path).
        assertEquals("third", ModelVault.withSingleDownload { "third" })
    }

    @Test
    fun specsCoverAllBigDownloads() {
        val ids = ModelVault.SPECS.map { it.id }.toSet()
        assertEquals(
            setOf("masry", "small", "midad", "midad-tokenizer", "voice"),
            ids
        )
        val totalMb = ModelVault.SPECS.sumOf { it.maxBytes } / 1_000_000
        assertTrue("vault covers the ~1.6GB downloads", totalMb > 1600)
    }
}
