package com.xlm.aperiolite.local

import android.content.Context
import com.xlm.aperiolite.core.AppLog
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt

/**
 * LiteRT（原 TFLite）反射适配：推理库已进包（见
 * app/build.gradle.kts 评估），这里反射调
 * org.tensorflow.lite.Interpreter，不直接 import——库被裁掉/
 * 版本对不上时降级明说，不让整个应用因缺类崩。
 * 按模型张量形状自适应：单输入四通道（图+蒙版）或双输入
 * （图、蒙版分开）、NHWC/NCHW、float32 或 int8/uint8 量化、
 * 固定或动态尺寸都认；认不出的形状明说失败走降级，
 * 不硬塞数据赌运气。只用 CPU（不加 GPU 库，包体积最小；
 * S20 Ultra 上 512 裁剪区 CPU 推理可接受，真机待验）。
 */
class ReflectiveLiteRtEngine(private val modelFile: File) :
    LamaEngine {

    override fun inpaint(pixels: IntArray, width: Int,
                         height: Int, mask: LamaMask): LamaResult {
        if (mask.isEmpty())
            return LamaResult.Failed("没选中要消除的区域")
        if (mask.areaRatio() > 0.9)
            return LamaResult.Failed(
                "选中区域几乎盖满整张图，没剩下背景可参考")
        val interpreterClass = try {
            Class.forName("org.tensorflow.lite.Interpreter")
        } catch (apErr: Throwable) { AppLog.swallowed("LamaEngine", apErr);
            return LamaResult.Unavailable(
                "本地修复推理库不在包里（这版没带上），" +
                    "LaMa 用不了")
        }
        var interpreter: Any? = null
        return try {
            val optionsClass = Class.forName(
                "org.tensorflow.lite.Interpreter\$Options")
            val options = optionsClass.getConstructor()
                .newInstance()
            runCatching {
                optionsClass.getMethod("setNumThreads",
                    Int::class.javaPrimitiveType)
                    .invoke(options, 4)
            }.onFailure { AppLog.swallowed("LamaEngine", it) }
            interpreter = interpreterClass
                .getConstructor(File::class.java, optionsClass)
                .newInstance(modelFile, options)
            runModel(interpreterClass, interpreter, pixels,
                width, height, mask)
        } catch (e: OutOfMemoryError) { AppLog.swallowed("LamaEngine", e);
            LamaResult.Failed(
                "LaMa 修复内存不够（模型较大），这处没修成")
        } catch (e: Throwable) {
            AppLog.log("LaMa修复", "推理失败：" +
                e.javaClass.simpleName)
            LamaResult.Failed(
                "LaMa 修复没跑成（模型可能不兼容或损坏），" +
                    "这处没修成")
        } finally {
            runCatching {
                interpreter?.javaClass?.getMethod("close")
                    ?.invoke(interpreter)
            }.onFailure { AppLog.swallowed("LamaEngine", it) }
        }
    }

    private data class TensorInfo(val shape: IntArray,
                                  val type: String,
                                  val scale: Float,
                                  val zeroPoint: Int)

    private fun tensorInfo(interpreterClass: Class<*>,
                           interpreter: Any, input: Boolean,
                           index: Int): TensorInfo {
        val tensor = interpreterClass.getMethod(
            if (input) "getInputTensor" else "getOutputTensor",
            Int::class.javaPrimitiveType)
            .invoke(interpreter, index)
        val tc = tensor.javaClass
        val shape = tc.getMethod("shape").invoke(tensor)
            as IntArray
        val type = tc.getMethod("dataType").invoke(tensor)
            .toString()
        var scale = 0f; var zp = 0
        runCatching {
            val qp = tc.getMethod("quantizationParams")
                .invoke(tensor)
            scale = qp.javaClass.getMethod("getScale")
                .invoke(qp) as Float
            zp = qp.javaClass.getMethod("getZeroPoint")
                .invoke(qp) as Int
        }.onFailure { AppLog.swallowed("LamaEngine", it) }
        return TensorInfo(shape, type, scale, zp)
    }

    /** 形状判布局：返回 (布局, 模型边长, 图在第几个输入)。 */
    private fun decideLayout(inputs: List<TensorInfo>):
        Triple<LamaTensorLogic.Layout, Int, Int>? {
        fun channelsLast(s: IntArray) =
            s.size == 4 && s[3] in 1..4
        fun channelsFirst(s: IntArray) =
            s.size == 4 && s[1] in 1..4 && s[3] !in 1..4
        if (inputs.size == 1) {
            val s = inputs[0].shape
            if (s.size != 4) return null
            return when {
                channelsLast(s) && s[3] == 4 -> Triple(
                    LamaTensorLogic.Layout.NHWC4,
                    if (s[1] > 0) s[1] else
                        LamaTensorLogic.MODEL_SIZE, 0)
                channelsFirst(s) && s[1] == 4 -> Triple(
                    LamaTensorLogic.Layout.NCHW4,
                    if (s[2] > 0) s[2] else
                        LamaTensorLogic.MODEL_SIZE, 0)
                else -> null
            }
        }
        if (inputs.size == 2) {
            // 图 3 通道、蒙版 1 通道，按通道数认谁是谁
            fun chans(s: IntArray): Int = when {
                channelsLast(s) -> s[3]
                channelsFirst(s) -> s[1]
                s.size == 3 -> 1
                else -> -1
            }
            val c0 = chans(inputs[0].shape)
            val c1 = chans(inputs[1].shape)
            val imageIdx = when {
                c0 == 3 && c1 == 1 -> 0
                c0 == 1 && c1 == 3 -> 1
                else -> return null
            }
            val s = inputs[imageIdx].shape
            val nchw = channelsFirst(s)
            val size = when {
                nchw && s[2] > 0 -> s[2]
                !nchw && s.size == 4 && s[1] > 0 -> s[1]
                else -> LamaTensorLogic.MODEL_SIZE
            }
            return Triple(
                if (nchw) LamaTensorLogic.Layout.NCHW3_MASK
                else LamaTensorLogic.Layout.NHWC3_MASK,
                size, imageIdx)
        }
        return null
    }

    private fun toBuffer(values: FloatArray,
                         info: TensorInfo): ByteBuffer {
        val buf = when (info.type) {
            "FLOAT32" -> ByteBuffer.allocateDirect(
                values.size * 4)
            "UINT8", "INT8" -> ByteBuffer.allocateDirect(
                values.size)
            else -> throw IllegalStateException(
                "unsupported tensor type " + info.type)
        }.order(ByteOrder.nativeOrder())
        when (info.type) {
            "FLOAT32" -> values.forEach { buf.putFloat(it) }
            "UINT8", "INT8" -> {
                val scale = if (info.scale > 0f) info.scale
                    else 1f / 255f
                values.forEach { v ->
                    val q = (v / scale).roundToInt() +
                        info.zeroPoint
                    buf.put(q.coerceIn(
                        if (info.type == "UINT8") 0 else -128,
                        if (info.type == "UINT8") 255 else 127)
                        .toByte())
                }
            }
        }
        buf.rewind()
        return buf
    }

    private fun fromBuffer(buf: ByteBuffer,
                           info: TensorInfo): FloatArray {
        buf.rewind()
        return when (info.type) {
            "FLOAT32" -> FloatArray(buf.remaining() / 4) {
                buf.getFloat()
            }
            "UINT8", "INT8" -> {
                val scale = if (info.scale > 0f) info.scale
                    else 1f / 255f
                FloatArray(buf.remaining()) {
                    val raw = buf.get().toInt()
                    val q = if (info.type == "UINT8")
                        raw and 0xFF else raw
                    (q - info.zeroPoint) * scale
                }
            }
            else -> throw IllegalStateException(
                "unsupported tensor type " + info.type)
        }
    }

    private fun runModel(interpreterClass: Class<*>,
                         interpreter: Any, pixels: IntArray,
                         width: Int, height: Int,
                         mask: LamaMask): LamaResult {
        val inputCount = interpreterClass
            .getMethod("getInputTensorCount")
            .invoke(interpreter) as Int
        val inputs = (0 until inputCount).map {
            tensorInfo(interpreterClass, interpreter, true, it)
        }
        val (layout, rawSize, imageIdx) = decideLayout(inputs)
            ?: return LamaResult.Failed(
                "这个模型文件的输入形状认不出（不是常见的 " +
                    "LaMa 修复模型），没法用")
        val size = rawSize.coerceIn(64, 1024)
        // 裁蒙版周围正方形带上下文 → 缩到模型尺寸
        val crop = LamaTensorLogic.cropSquare(mask)
        val cropPx = LamaTensorLogic.cropPixels(
            pixels, width, crop[0], crop[1], crop[2])
        val cropMask = LamaTensorLogic.cropMask(
            mask, crop[0], crop[1], crop[2])
        val modelPx = LamaTensorLogic.resizePixels(
            cropPx, crop[2], crop[2], size, size)
        val modelMask = LamaTensorLogic.resizeMask(
            cropMask, size, size).dilate(1)
        val packed = LamaTensorLogic.packFloat(
            modelPx, modelMask, layout)
        // 按模型输入顺序摆：双输入时 packed=[图,蒙版]
        val ordered: List<FloatArray> = when {
            packed.size == 1 -> packed
            imageIdx == 0 -> packed
            else -> listOf(packed[1], packed[0])
        }
        // 动态尺寸模型先 resizeInput 再 allocate
        val resize = interpreterClass.getMethod("resizeInput",
            Int::class.javaPrimitiveType, IntArray::class.java)
        ordered.forEachIndexed { idx, values ->
            val shape = inputs[idx].shape
            val want = when {
                layout == LamaTensorLogic.Layout.NHWC4 ->
                    intArrayOf(1, size, size, 4)
                layout == LamaTensorLogic.Layout.NCHW4 ->
                    intArrayOf(1, 4, size, size)
                layout == LamaTensorLogic.Layout.NHWC3_MASK ->
                    if (idx == imageIdx)
                        intArrayOf(1, size, size, 3)
                    else intArrayOf(1, size, size, 1)
                else -> if (idx == imageIdx)
                    intArrayOf(1, 3, size, size)
                else intArrayOf(1, 1, size, size)
            }
            if (!shape.contentEquals(want)) {
                runCatching {
                    resize.invoke(interpreter, idx, want)
                }.onFailure { AppLog.swallowed("LamaEngine", it) }
            }
            check(values.size == want.fold(1) { a, b -> a * b }) {
                "packed size mismatch"
            }
        }
        runCatching {
            interpreterClass.getMethod("allocateTensors")
                .invoke(interpreter)
        }.onFailure { AppLog.swallowed("LamaEngine", it) }
        val outInfo = tensorInfo(interpreterClass, interpreter,
            false, 0)
        val outShape = outInfo.shape
        val outNchw = outShape.size == 4 && outShape[1] == 3
        val outBytes = size * size * 3 *
            if (outInfo.type == "FLOAT32") 4 else 1
        val outBuf = ByteBuffer.allocateDirect(outBytes)
            .order(ByteOrder.nativeOrder())
        val inBufs = ordered.mapIndexed { idx, values ->
            toBuffer(values, inputs[idx]) as Any
        }.toTypedArray()
        val outputs = HashMap<Int, Any>()
        outputs[0] = outBuf
        interpreterClass.getMethod(
            "runForMultipleInputsOutputs",
            Array<Any>::class.java, Map::class.java)
            .invoke(interpreter, inBufs, outputs)
        val outValues = fromBuffer(outBuf, outInfo)
        if (outValues.size < size * size * 3)
            return LamaResult.Failed(
                "LaMa 输出不完整，这处没修成")
        val filledModel = LamaTensorLogic.unpackFloat(
            outValues, size, outNchw)
        // 缩回裁剪区 → 贴回整图 → 只换蒙版内（羽化边缘）
        val filledCrop = LamaTensorLogic.resizePixels(
            filledModel, size, size, crop[2], crop[2])
        val filledFull = pixels.copyOf()
        for (y in 0 until crop[2]) {
            System.arraycopy(filledCrop, y * crop[2],
                filledFull, (crop[1] + y) * width + crop[0],
                crop[2])
        }
        val out = LamaTensorLogic.composite(
            pixels, filledFull, mask.dilate(1))
        return LamaResult.Done(out,
            "已用本地 LaMa 模型修复（手机本机算的，没上传）")
    }
}

object LamaEngines {
    /** 推理库在不在包里（反射探活，不加载模型）。 */
    fun runtimePresent(): Boolean = try {
        Class.forName("org.tensorflow.lite.Interpreter")
        true
    } catch (_: Throwable) { false }

    /**
     * 建引擎：没模型/模型坏/没推理库返回 null+通俗原因，
     * 调用方据此降级并把原因说给用户听。
     */
    fun create(ctx: Context): Pair<LamaEngine?, String> {
        val st = LamaModelStore.status(ctx)
        if (!st.usable || st.file == null)
            return null to ("LaMa 没用上：" + st.plainText)
        if (!runtimePresent())
            return null to ("LaMa 没用上：本地修复推理库不在" +
                "这版包里，模型下好了也跑不了")
        return ReflectiveLiteRtEngine(st.file) to ""
    }
}
