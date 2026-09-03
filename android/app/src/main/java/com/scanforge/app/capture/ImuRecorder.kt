package com.scanforge.app.capture

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * IMU 记录器：与相机帧同源时钟（elapsedRealtimeNanos）采集陀螺仪/加速度计，
 * 导出 JSONL 供桌面位姿精化（VINS/BA）使用。
 *
 * 时间对齐关键点（见调研 docs/05）：
 *  - Camera2 CaptureResult.SENSOR_TIMESTAMP 与 SensorEvent.timestamp 均为
 *    同一单调时钟基（前提 SENSOR_INFO_TIMESTAMP_SOURCE == REALTIME），
 *    可直接相减对齐。
 */
class ImuRecorder(context: Context) : SensorEventListener {

    // applicationContext 的 getSystemService 在 Activity onCreate 之前也可用
    // （Activity 实例字段初始化阶段传 this 进来时，Activity.getSystemService 尚未就绪会直接崩）
    private val sm = context.applicationContext
        .getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val samples = ConcurrentLinkedQueue<Sample>()
    private var recording = false

    data class Sample(val tNs: Long, val gyro: FloatArray, val accel: FloatArray)

    fun start(rateUs: Int = 5000) { // 默认 200Hz
        if (recording) return
        samples.clear()
        recording = true
        listOf(
            Sensor.TYPE_GYROSCOPE to rateUs,
            Sensor.TYPE_LINEAR_ACCELERATION to rateUs,
            Sensor.TYPE_GAME_ROTATION_VECTOR to rateUs,
        ).forEach { (type, us) ->
            sm.getDefaultSensor(type)?.let { s ->
                sm.registerListener(this, s, us)
            }
        }
    }

    fun stop() {
        recording = false
        sm.unregisterListener(this)
    }

    override fun onSensorChanged(event: SensorEvent) {
        if (!recording) return
        when (event.sensor.type) {
            Sensor.TYPE_GYROSCOPE -> samples.add(
                Sample(nowNs(), event.values.copyOf(), lastAccel.copyOf())
            )
            Sensor.TYPE_LINEAR_ACCELERATION -> {
                lastAccel = event.values.copyOf()
                samples.add(Sample(nowNs(), lastGyro.copyOf(), lastAccel.copyOf()))
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    private var lastGyro = FloatArray(3)
    private var lastAccel = FloatArray(3)

    private fun nowNs(): Long {
        // SensorEvent.timestamp 与 SystemClock.elapsedRealtimeNanos 同基（API 20+）
        return SystemClock.elapsedRealtimeNanos()
    }

    /** 导出为 JSONL：每行 {t, gx,gy,gz, ax,ay,az}，t 单位纳秒（elapsedRealtime 基） */
    fun exportTo(file: File) {
        val arr = JSONArray()
        samples.forEach { s ->
            arr.put(JSONObject().apply {
                put("t", s.tNs)
                put("g", JSONArray(doubleArrayOf(
                    s.gyro[0].toDouble(), s.gyro[1].toDouble(), s.gyro[2].toDouble())))
                put("a", JSONArray(doubleArrayOf(
                    s.accel[0].toDouble(), s.accel[1].toDouble(), s.accel[2].toDouble())))
            })
        }
        file.writeText(arr.toString())
    }

    val sampleCount: Int get() = samples.size
}
