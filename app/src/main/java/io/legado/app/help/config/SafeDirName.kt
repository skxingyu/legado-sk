package io.legado.app.help.config

import java.io.File

/**
 * 主题包 / 封面集 / 导航栏配置的目录名都来自导入文件，直接 `File(root, dirName)` 拼接时
 * `..` 或路径分隔符会越出 root；覆盖导入还会递归删除目标目录，等于给了任意目录删除能力。
 * 这里统一强制「必须是 root 的直接子目录」，不合法直接报错，不静默改名。
 */
internal fun requireSafeChildDirName(root: File, dirName: String): String {
    require(dirName.isNotBlank()) { "目录名不能为空" }
    require(dirName != "." && dirName != "..") { "非法目录名: $dirName" }
    require('/' !in dirName && '\\' !in dirName && '\u0000' !in dirName) {
        "非法目录名: $dirName"
    }
    val rootCanonical = root.canonicalFile
    require(File(rootCanonical, dirName).canonicalFile.parentFile == rootCanonical) {
        "非法目录名: $dirName"
    }
    return dirName
}
