package io.legado.app.help.config

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SafeDirNameTest {

    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun acceptsPlainDirectoryNames() {
        val root = temp.newFolder("day")
        assertEquals("白", requireSafeChildDirName(root, "白"))
        assertEquals("MD3·墨墟", requireSafeChildDirName(root, "MD3·墨墟"))
        assertEquals("a.b", requireSafeChildDirName(root, "a.b"))
    }

    @Test
    fun rejectsTraversalAndSeparators() {
        val root = temp.newFolder("day")
        listOf("..", "../x", "a/b", "a\\b", "/abs/path", "", "  ").forEach { name ->
            assertThrows(IllegalArgumentException::class.java) {
                requireSafeChildDirName(root, name)
            }
        }
    }

    @Test
    fun rejectsSymlinkEscapingRoot() {
        val root = temp.newFolder("day")
        val outside = temp.newFolder("outside")
        val link = java.io.File(root, "link")
        if (!runCatching { java.nio.file.Files.createSymbolicLink(link.toPath(), outside.toPath()) }
                .isSuccess
        ) {
            return // 平台不支持符号链接时跳过（测试环境无权限）
        }
        // Windows 的 JVM 不做 realpath，canonicalPath 不会解开符号链接（实测）；
        // 只有会解析链接的平台才能验证这条防线。
        org.junit.Assume.assumeTrue(
            "当前 JVM 不解析符号链接，无法验证",
            link.canonicalPath != link.absolutePath
        )
        assertThrows(IllegalArgumentException::class.java) {
            requireSafeChildDirName(root, "link")
        }
    }
}
