package io.legado.app.data.entities

import androidx.room.ColumnInfo
import androidx.room.Entity

/**
 * 按书×按日阅读时长明细（旁路聚合表，日期口径同 readRecordDaily）。
 * 计时总体系（ReadBook.upReadTime）不变，本表只记录明细。
 */
@Entity(tableName = "readRecordDetail", primaryKeys = ["deviceId", "bookName", "date"])
data class ReadRecordDetail(
    var deviceId: String = "",
    var bookName: String = "",
    var date: String = "",
    @ColumnInfo(defaultValue = "0")
    var readTime: Long = 0L,
    @ColumnInfo(defaultValue = "0")
    var lastRead: Long = System.currentTimeMillis()
)
