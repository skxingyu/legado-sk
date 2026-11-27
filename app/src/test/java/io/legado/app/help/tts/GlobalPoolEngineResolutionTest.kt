package io.legado.app.help.tts

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 全局兜底池的引擎解析：池自己的引擎必须压过旧的共享多角色引擎，
 * 否则「选内置语音包引擎的音色」会被残留的脚本引擎遮蔽（平板实测缺陷）。
 */
class GlobalPoolEngineResolutionTest {

    private val facade = TtsEngineSetting(
        id = TtsEngineStore.VOICE_DIRECTORY_ID,
        name = "内置语音包引擎",
        type = TtsEngineType.SCRIPT,
        builtIn = true
    )
    private val test = TtsEngineSetting(id = "test", name = "测试引擎", type = TtsEngineType.SCRIPT)
    private val disabled = TtsEngineSetting(
        id = "off",
        name = "已禁用",
        type = TtsEngineType.SCRIPT,
        enabled = false
    )
    private val engines = listOf(facade, test, disabled).associateBy { it.id }
    private val resolver: (String?) -> TtsEngineSetting? = { id -> id?.let { engines[it] } }

    private fun resolve(poolEngineId: String?, sharedEngineId: String?) =
        ReadAloudTtsRouter.resolvePoolEngine(poolEngineId, sharedEngineId, facade, resolver)

    @Test
    fun poolEngineWinsOverSharedEngine() {
        assertEquals(test, resolve("test", "other"))
    }

    @Test
    fun facadePoolEngineWinsOverStaleSharedEngine() {
        assertEquals(facade, resolve(TtsEngineStore.VOICE_DIRECTORY_ID, "test"))
    }

    @Test
    fun blankPoolEngineFallsBackToSharedThenFacade() {
        assertEquals(test, resolve("", "test"))
        assertEquals(facade, resolve(null, ""))
    }

    @Test
    fun disabledPoolEngineFallsBackToFacade() {
        assertEquals(facade, resolve("off", null))
    }
}
