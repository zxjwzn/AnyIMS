package io.github.anyims.ims

import android.os.PersistableBundle
import android.telephony.ims.stub.ImsConfigImplBase
import io.github.anyims.util.AnyImsLog
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor

class SoftImsConfigImpl(
    private val slotId: Int,
    executor: Executor
) : ImsConfigImplBase(executor) {

    private val intValues = ConcurrentHashMap<Int, Int>().apply {
        // Common AOSP ImsConfig.ConfigConstants defaults:
        // 10 = VLT_SETTING_ENABLED, 11 = LVC_SETTING_ENABLED, 26 = VOICE_OVER_WIFI_ROAMING,
        // 27 = VOICE_OVER_WIFI_MODE (2 = WIFI_PREFERRED), 28 = VOICE_OVER_WIFI_SETTING_ENABLED
        put(10, 1)
        put(26, 1)
        put(27, 2)
        put(28, 1)
    }
    private val stringValues = ConcurrentHashMap<Int, String>()

    override fun setConfig(item: Int, value: Int): Int {
        AnyImsLog.i("Config[s$slotId]", "setConfig(item=$item, value=$value)")
        intValues[item] = value
        return CONFIG_RESULT_SUCCESS
    }

    override fun setConfig(item: Int, value: String?): Int {
        AnyImsLog.i("Config[s$slotId]", "setConfig(item=$item, value=$value)")
        if (value != null) stringValues[item] = value
        return CONFIG_RESULT_SUCCESS
    }

    override fun getConfigInt(item: Int): Int {
        val v = intValues[item] ?: CONFIG_RESULT_UNKNOWN
        AnyImsLog.i("Config[s$slotId]", "getConfigInt(item=$item) -> $v")
        return v
    }

    override fun getConfigString(item: Int): String? {
        val v = stringValues[item]
        AnyImsLog.i("Config[s$slotId]", "getConfigString(item=$item) -> $v")
        return v
    }

    override fun updateImsCarrierConfigs(bundle: PersistableBundle?) {
        AnyImsLog.i("Config[s$slotId]", "updateImsCarrierConfigs(keys=${bundle?.keySet()?.size ?: 0})")
    }
}
