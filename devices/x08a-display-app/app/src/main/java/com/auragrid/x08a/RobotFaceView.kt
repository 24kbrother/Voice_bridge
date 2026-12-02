package com.auragrid.x08a

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.util.SparseArray
import android.view.View
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

class RobotFaceView(context: Context, private val isPreview: Boolean = false) : View(context) {

    enum class State {
        IDLE, LISTENING, THINKING, SPEAKING, ERROR
    }

    enum class Character(val label: String) {
        ROBOT("暖色机器人"), CLOUD("小云童"), SPROUT("小芽精灵"), BIG_EARS("大耳机器人"), SHIELD_DOG("刀盾狗")
    }

    var character: Character = Character.ROBOT
        set(value) {
            if (field == value) return
            field = value
            invalidate()
        }

    @Volatile
    var faceState: State = State.IDLE
        set(value) {
            if (field == value) return
            field = value
            postInvalidate()
        }

    @Volatile
    var emotion: String = "neutral"
        set(value) {
            val normalized = value.lowercase()
            if (field == normalized) return
            field = normalized
            postInvalidate()
        }

    @Volatile
    var audioLevel: Float = 0f
        set(value) {
            field = value.coerceIn(0f, 1f)
        }

    @Volatile
    var playbackLevel: Float = 0f
        set(value) {
            field = value.coerceIn(0f, 1f)
        }

    @Volatile
    var inFollowUp: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            postInvalidate()
        }

    @Volatile
    private var wakePulseStartMs: Long = 0L

    fun triggerWakePulse() {
        wakePulseStartMs = System.currentTimeMillis()
        postInvalidate()
    }

    private var smoothedMicLevel = 0f
    private var smoothedPlayLevel = 0f
    private var attached = false
    private var animating = true
    var levelProvider: (() -> FloatArray)? = null
    private val startMs = System.currentTimeMillis()

    // Smoothly interpolated visual state
    private var curR = 34f
    private var curG = 211f
    private var curB = 238f
    private var curScaleW = 1f
    private var curScaleH = 1f
    private var curLookX = 0f
    private var curLookY = 0f
    private var mouthOpen = 0f

    private var listenWaveAlpha = 0f
    private var thinkingDotsAlpha = 0f
    private var errorDotAlpha = 0f

    private val wavePath = Path()
    private val facePath = Path()
    private val tonguePath = Path()
    private val cloudBodyPath = Path()
    private val cloudStarPath = Path()
    private val sproutLeafPath = Path()

    init {
        cloudBodyPath.moveTo(-101f, 19f)
        cloudBodyPath.cubicTo(-108f, -5f, -89f, -34f, -59f, -34f)
        cloudBodyPath.cubicTo(-47f, -77f, 9f, -83f, 37f, -52f)
        cloudBodyPath.cubicTo(62f, -60f, 84f, -36f, 83f, -17f)
        cloudBodyPath.cubicTo(122f, -7f, 119f, 52f, 74f, 58f)
        cloudBodyPath.cubicTo(57f, 73f, 34f, 73f, 20f, 67f)
        cloudBodyPath.cubicTo(-8f, 80f, -38f, 74f, -54f, 62f)
        cloudBodyPath.cubicTo(-83f, 69f, -108f, 46f, -101f, 19f)
        cloudBodyPath.close()

        cloudStarPath.moveTo(11f, -54f)
        cloudStarPath.cubicTo(-2f, -70f, 16f, -94f, 37f, -88f)
        cloudStarPath.cubicTo(60f, -84f, 51f, -52f, 87f, -56f)
        cloudStarPath.cubicTo(77f, -37f, 31f, -34f, 11f, -54f)
        cloudStarPath.close()

        sproutLeafPath.moveTo(0f, -45f)
        sproutLeafPath.quadTo(-52f, -45f, -58f, -84f)
        sproutLeafPath.quadTo(-17f, -95f, 0f, -45f)
        sproutLeafPath.moveTo(0f, -45f)
        sproutLeafPath.quadTo(6f, -101f, 58f, -98f)
        sproutLeafPath.quadTo(52f, -52f, 0f, -45f)
    }
    private val facePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeCap = Paint.Cap.ROUND
    }
    private val characterFrames = SparseArray<Bitmap>()
    private val imagePaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val imageBounds = RectF(-141f, -148f, 141f, 134f)
    // Regions in the 640 px speaking sprite. The lower strip is plain muzzle color.
    private val bigEarsMouthSource = Rect(286, 277, 354, 310)
    private val bigEarsMuzzleSource = Rect(286, 310, 354, 312)
    private val bigEarsMouthDest = RectF()
    private val shieldDogBody by lazy { BitmapFactory.decodeResource(resources, R.drawable.shield_dog_body) }
    private val shieldDogSourceBounds = RectF(0f, 0f, 1451f, 1084f)
    private val shieldDogInk = Color.rgb(48, 26, 33)
    private val cream = Color.rgb(255, 239, 204)
    private val ink = Color.rgb(52, 33, 31)
    private val peach = Color.rgb(249, 163, 128)
    private val gold = Color.rgb(239, 168, 65)
    private val mint = Color.rgb(188, 231, 201)
    private val leaf = Color.rgb(143, 197, 83)
    private val leafVein = Color.rgb(76, 130, 55)
    private val mouth = Color.rgb(150, 57, 46)
    private val tongue = Color.rgb(235, 126, 103)
    private val fluidRibbonPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    fun setAnimating(on: Boolean) {
        if (animating == on) return
        animating = on
        removeCallbacks(ticker)
        if (on && attached && !isPreview) {
            post(ticker)
        } else {
            smoothedMicLevel = 0f
            smoothedPlayLevel = 0f
        }
    }

    private fun frameIntervalMs(): Long = when (faceState) {
        State.LISTENING, State.SPEAKING -> 33L
        State.THINKING -> 50L
        State.ERROR -> 100L
        State.IDLE -> if (wakePulseStartMs > 0L && System.currentTimeMillis() - wakePulseStartMs < 400L) 33L else 66L
    }

    private val ticker = object : Runnable {
        override fun run() {
            if (!attached || !animating) return
            levelProvider?.invoke()?.let {
                audioLevel = it[0]
                playbackLevel = it[1]
            }
            smoothedMicLevel = smoothedMicLevel * 0.65f + audioLevel * 0.35f
            smoothedPlayLevel = smoothedPlayLevel * 0.55f + playbackLevel * 0.45f
            invalidate()
            postDelayed(this, frameIntervalMs())
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        attached = true
        if (!isPreview && animating) post(ticker)
    }

    override fun onDetachedFromWindow() {
        attached = false
        removeCallbacks(ticker)
        super.onDetachedFromWindow()
    }

    private fun targetAccentColor(): Int = when (faceState) {
        State.IDLE -> when (emotion) {
            "happy" -> Color.parseColor("#34D399")
            "sad" -> Color.parseColor("#60A5FA")
            else -> Color.parseColor("#22D3EE")
        }
        State.LISTENING -> if (inFollowUp) Color.parseColor("#14B8A6") else Color.parseColor("#10B981")
        State.THINKING -> Color.parseColor("#A78BFA")
        State.SPEAKING -> Color.parseColor("#38BDF8")
        State.ERROR -> Color.parseColor("#F87171")
    }

    private fun lerp(cur: Float, target: Float, rate: Float): Float = cur + (target - cur) * rate

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val nowMs = System.currentTimeMillis()
        val now = if (isPreview) 0f else (nowMs - startMs) / 1000f

        // Smooth color transition
        val targetColor = targetAccentColor()
        curR = lerp(curR, Color.red(targetColor).toFloat(), 0.16f)
        curG = lerp(curG, Color.green(targetColor).toFloat(), 0.16f)
        curB = lerp(curB, Color.blue(targetColor).toFloat(), 0.16f)
        val r = curR.toInt().coerceIn(0, 255)
        val g = curG.toInt().coerceIn(0, 255)
        val b = curB.toInt().coerceIn(0, 255)

        // Smooth alpha transitions for each peripheral indicator
        listenWaveAlpha = lerp(listenWaveAlpha, if (faceState == State.LISTENING) 1f else 0f, 0.18f)
        thinkingDotsAlpha = lerp(thinkingDotsAlpha, if (faceState == State.THINKING) 1f else 0f, 0.18f)
        errorDotAlpha = lerp(errorDotAlpha, if (faceState == State.ERROR) 1f else 0f, 0.18f)

        // Smooth eye expression geometry targets
        val targetScaleW = when (faceState) {
            State.LISTENING -> 1.05f + smoothedMicLevel * 0.04f
            State.THINKING -> 0.96f
            State.ERROR -> 1.04f
            else -> 1f
        }
        val targetScaleH = when {
            faceState == State.LISTENING -> 1.08f + smoothedMicLevel * 0.14f
            faceState == State.THINKING -> 0.74f
            faceState == State.SPEAKING -> 0.94f + smoothedPlayLevel * 0.08f
            faceState == State.ERROR -> 0.62f
            emotion == "happy" -> 0.88f
            else -> 1f
        }
        val targetLookX = when (faceState) {
            State.THINKING -> 20f + sin(now * 2.1f) * 6f
            State.IDLE -> sin(now * 0.85f) * 6f
            else -> 0f
        }
        val targetLookY = when (faceState) {
            State.THINKING -> -12f + cos(now * 1.8f) * 3f
            State.SPEAKING -> -smoothedPlayLevel * 10f - abs(sin(now * 6.5f)) * (3f + smoothedPlayLevel * 6f)
            State.LISTENING -> sin(now * 2.2f) * 3f - smoothedMicLevel * 4f
            State.ERROR -> 10f
            else -> sin(now * 2.0f) * 4f
        }
        curScaleW = lerp(curScaleW, targetScaleW, 0.18f)
        curScaleH = lerp(curScaleH, targetScaleH, 0.18f)
        curLookX = lerp(curLookX, targetLookX, 0.14f)
        curLookY = lerp(curLookY, targetLookY, 0.18f)
        val targetMouth = if (faceState == State.SPEAKING) {
            (playbackLevel * 0.55f + smoothedPlayLevel * 0.65f).coerceAtMost(1f)
        } else {
            0f
        }
        mouthOpen = if (faceState == State.SPEAKING) lerp(mouthOpen, targetMouth, 0.48f) else 0f

        // Brief lift and stretch when the wake word is recognized.
        val pulseElapsed = nowMs - wakePulseStartMs
        val pulseActive = wakePulseStartMs > 0L && pulseElapsed in 0L..320L
        val pulseProgress = if (pulseActive) (pulseElapsed / 320f).coerceIn(0f, 1f) else 0f
        val pulseBump = if (pulseActive) sin(pulseProgress * PI).toFloat() else 0f

        // Natural blink every ~4.2s unless THINKING or ERROR
        val blinkPhase = now % 4.2f
        val blinkScale = if (faceState != State.THINKING && faceState != State.ERROR && blinkPhase in 3.95f..4.12f) {
            val mid = abs(blinkPhase - 4.035f) / 0.085f
            mid.coerceIn(0.08f, 1f)
        } else {
            1f
        }

        val cx = w / 2f
        val scale = if (isPreview) minOf(w / 300f, h / 225f) else minOf(w / 620f, h / 450f)
        val faceCenterY = h * if (isPreview) 0.53f else 0.365f
        canvas.save()
        canvas.translate(cx, faceCenterY - pulseBump * 9f * scale)
        canvas.scale(scale * (1f + pulseBump * 0.08f), scale * (1f + pulseBump * 0.08f))
        when (character) {
            Character.BIG_EARS -> drawBigEars(canvas)
            Character.SHIELD_DOG -> drawShieldDog(canvas, blinkScale)
            else -> drawCharacter(canvas, blinkScale, now)
        }
        canvas.restore()

        val waveY = h * 0.635f

        // Lower zone (LISTENING): 3 layered fluid sinusoidal wave ribbons driven by mic RMS
        if (listenWaveAlpha > 0.02f) {
            val ribbonW = minOf(w * 0.54f, 540f)
            val startX = cx - ribbonW / 2f
            val baseAmp = 8f + smoothedMicLevel * 46f
            drawFluidRibbon(canvas, startX, waveY, ribbonW, baseAmp, now * 5.2f, 2.2f, 4.5f, Color.argb((225 * listenWaveAlpha).toInt(), r, g, b))
            drawFluidRibbon(canvas, startX, waveY, ribbonW, baseAmp * 0.72f, now * 3.8f + 1.4f, 2.8f, 3.2f, Color.argb((130 * listenWaveAlpha).toInt(), r, g, b))
            drawFluidRibbon(canvas, startX, waveY, ribbonW, baseAmp * 0.48f, -now * 3.1f + 2.6f, 1.7f, 2.5f, Color.argb((75 * listenWaveAlpha).toInt(), r, g, b))
        }
    }

    private fun drawBigEars(canvas: Canvas) {
        val frameId = when (faceState) {
            State.IDLE, State.ERROR -> R.drawable.big_ears_idle
            State.LISTENING -> R.drawable.big_ears_listening
            State.THINKING -> R.drawable.big_ears_thinking
            State.SPEAKING -> R.drawable.big_ears_speaking
        }
        val frame = characterFrames[frameId] ?: BitmapFactory.decodeResource(resources, frameId).also {
            characterFrames.put(frameId, it)
        }
        canvas.drawBitmap(frame, null, imageBounds, imagePaint)

        if (faceState == State.SPEAKING) {
            drawBigEarsMouth(canvas, frame)
        }
        if (faceState == State.ERROR) {
            facePaint.color = Color.rgb(248, 113, 113)
            canvas.drawCircle(120f, -94f, 5f, facePaint)
        }
    }

    private fun drawBigEarsMouth(canvas: Canvas, frame: Bitmap) {
        val level = (mouthOpen * 1.65f).coerceIn(0f, 1f)
        val scale = imageBounds.width() / frame.width
        val left = imageBounds.left + bigEarsMouthSource.left * scale
        val right = imageBounds.left + bigEarsMouthSource.right * scale
        val top = imageBounds.top + bigEarsMouthSource.top * scale
        val mouthBottom = top + bigEarsMouthSource.height() * scale * lerp(0.12f, 1f, level)
        val muzzleBottom = imageBounds.top + bigEarsMuzzleSource.bottom * scale

        bigEarsMouthDest.set(left, top, right, mouthBottom)
        canvas.drawBitmap(frame, bigEarsMouthSource, bigEarsMouthDest, imagePaint)
        bigEarsMouthDest.set(left, mouthBottom, right, muzzleBottom)
        canvas.drawBitmap(frame, bigEarsMuzzleSource, bigEarsMouthDest, imagePaint)
    }

    private fun drawShieldDog(canvas: Canvas, blinkScale: Float) {
        val listening = faceState == State.LISTENING
        val thinking = faceState == State.THINKING
        val speaking = faceState == State.SPEAKING

        // Draw the facial rig in the original sprite's pixel coordinates.
        canvas.save()
        canvas.scale(0.204f, 0.204f)
        canvas.translate(-725.5f, -582f)
        canvas.drawBitmap(shieldDogBody, null, shieldDogSourceBounds, imagePaint)

        val openness = when {
            listening -> 27f + smoothedMicLevel * 5f
            thinking -> 19f
            speaking -> 21f + mouthOpen * 6f
            else -> 14f
        } * blinkScale
        val gazeX = if (thinking) -15f else curLookX * 0.28f
        val gazeY = if (thinking) -6f else 1f
        val tilt = if (listening) 3f else 13f
        drawShieldDogEye(canvas, 773f, 341f, 50f, openness, tilt, gazeX, gazeY)
        drawShieldDogEye(canvas, 919f, 334f, 43f, openness * 0.9f, -tilt, gazeX, gazeY)

        facePaint.color = shieldDogInk
        facePaint.strokeWidth = 8f
        canvas.drawLine(897f, 440f, 897f, 461f, facePaint)
        facePath.reset()
        facePath.moveTo(812f, if (listening) 458f else 451f)
        val bottom = if (thinking) 476f else 483f
        facePath.cubicTo(839f, bottom, 862f, bottom, 897f, 461f)
        facePath.quadTo(925f, 478f, 942f, 454f)
        if (speaking) {
            val opening = (mouthOpen * 1.6f).coerceIn(0f, 1f)
            val depth = 10f + opening * 57f
            facePath.cubicTo(935f, 467f + depth, 831f, 467f + depth, 812f, 451f)
            facePath.close()
            canvas.drawPath(facePath, facePaint)
            if (opening > 0.18f) {
                facePaint.color = tongue
                val tongueY = 476f + depth * 0.52f
                canvas.drawOval(854f, tongueY - 6f, 912f, tongueY + 6f, facePaint)
            }
        } else {
            facePaint.style = Paint.Style.STROKE
            canvas.drawPath(facePath, facePaint)
            facePaint.style = Paint.Style.FILL
        }
        if (thinking) {
            facePaint.color = cream
            canvas.drawCircle(1028f, 231f, 9f, facePaint)
            canvas.drawCircle(1057f, 205f, 13f, facePaint)
        }
        canvas.restore()
    }

    private fun drawShieldDogEye(
        canvas: Canvas, x: Float, y: Float, halfWidth: Float, height: Float,
        tilt: Float, gazeX: Float, gazeY: Float
    ) {
        canvas.save()
        canvas.translate(x, y)
        canvas.rotate(tilt)
        facePaint.color = shieldDogInk
        facePaint.strokeWidth = 9f
        if (height < 4f) {
            canvas.drawLine(-halfWidth * 0.82f, 0f, halfWidth * 0.82f, 0f, facePaint)
        } else {
            facePath.reset()
            facePath.moveTo(-halfWidth, 0f)
            facePath.quadTo(0f, -height * 2f, halfWidth, -height * 0.18f)
            facePath.quadTo(0f, height * 2f, -halfWidth, 0f)
            facePath.close()
            facePaint.color = cream
            canvas.drawPath(facePath, facePaint)

            canvas.save()
            canvas.clipPath(facePath)
            val pupilX = (gazeX - 7f).coerceIn(-22f, 18f)
            val pupilY = gazeY.coerceIn(-7f, 7f)
            facePaint.color = shieldDogInk
            canvas.drawOval(pupilX - 18f, pupilY - 23f, pupilX + 18f, pupilY + 23f, facePaint)
            facePaint.color = Color.WHITE
            canvas.drawCircle(pupilX - 6f, pupilY - 6f, 5.5f, facePaint)
            canvas.restore()

            facePaint.color = shieldDogInk
            facePaint.style = Paint.Style.STROKE
            canvas.drawPath(facePath, facePaint)
            facePaint.style = Paint.Style.FILL
        }
        canvas.restore()
    }

    private fun drawCharacter(canvas: Canvas, blink: Float, time: Float) {
        val isRobot = character == Character.ROBOT
        val isThinking = faceState == State.THINKING

        when (character) {
            Character.ROBOT, Character.BIG_EARS, Character.SHIELD_DOG -> Unit
            Character.CLOUD -> {
                facePaint.color = cream
                canvas.drawPath(cloudBodyPath, facePaint)

                facePaint.color = gold
                canvas.drawPath(cloudStarPath, facePaint)
                facePaint.style = Paint.Style.STROKE
                facePaint.strokeWidth = 4f
                facePaint.color = cream
                canvas.drawArc(18f, -76f, 49f, -48f, 35f, 252f, false, facePaint)
                facePaint.style = Paint.Style.FILL
            }
            Character.SPROUT -> {
                canvas.save()
                val tilt = if (isThinking) 12f else sin(time * 2.4f) * 3f
                canvas.rotate(tilt, 0f, -48f)
                facePaint.color = leaf
                canvas.drawPath(sproutLeafPath, facePaint)
                facePaint.color = leafVein
                facePaint.strokeWidth = 3f
                canvas.drawLine(0f, -45f, -33f, -72f, facePaint)
                canvas.drawLine(0f, -45f, 36f, -82f, facePaint)
                canvas.restore()
                facePaint.color = mint
                canvas.drawOval(-86f, -55f, 86f, 75f, facePaint)
            }
        }

        val spacing = if (isRobot) 39f else 29f
        val eyeY = if (isRobot) -10f else 6f
        val eyeRadiusX = (if (isRobot) 22f else 9f) * curScaleW
        val eyeRadiusY = ((if (isRobot) 28f else 13f) * curScaleH * blink).coerceAtLeast(2f)
        drawEye(canvas, -spacing, eyeY, eyeRadiusX, eyeRadiusY, isRobot, blink)
        drawEye(canvas, spacing, eyeY, eyeRadiusX, eyeRadiusY, isRobot, blink)

        val cheekX = if (isRobot) 64f else 54f
        val cheekY = if (isRobot) 26f else 32f
        facePaint.color = peach
        canvas.drawOval(-cheekX - 11f, cheekY - 6f, -cheekX + 11f, cheekY + 6f, facePaint)
        canvas.drawOval(cheekX - 11f, cheekY - 6f, cheekX + 11f, cheekY + 6f, facePaint)

        val mouthY = if (isRobot) 31f else 38f
        facePaint.color = if (isRobot) cream else ink
        when {
            faceState == State.SPEAKING -> drawSpeakingExpression(canvas, mouthY)
            isThinking -> canvas.drawOval(-4f, mouthY - 5f, 4f, mouthY + 5f, facePaint)
            else -> {
                facePaint.style = Paint.Style.STROKE
                facePaint.strokeWidth = 4f
                val smile = when {
                    faceState == State.ERROR -> -36f
                    faceState == State.LISTENING -> 12f
                    emotion == "sad" -> -22f
                    emotion == "happy" -> 36f
                    else -> 24f
                }
                if (smile < 0f) {
                    canvas.drawArc(-10f, mouthY - 1f, 10f, mouthY + 13f, 270f + smile, -2f * smile, false, facePaint)
                } else {
                    canvas.drawArc(-10f, mouthY - 11f, 10f, mouthY + 3f, 90f - smile, 2f * smile, false, facePaint)
                }
                facePaint.style = Paint.Style.FILL
            }
        }

        facePaint.color = cream
        if (thinkingDotsAlpha > 0.02f) {
            facePaint.alpha = (255f * thinkingDotsAlpha).toInt()
            canvas.drawCircle(103f, -49f, 4f, facePaint)
            canvas.drawCircle(117f, -62f, 6f, facePaint)
            facePaint.alpha = 255
        }
        if (errorDotAlpha > 0.02f) {
            facePaint.color = Color.argb((210f * errorDotAlpha).toInt(), 248, 113, 113)
            canvas.drawCircle(109f, -52f, 5f, facePaint)
        }
    }

    private fun drawSpeakingExpression(canvas: Canvas, mouthY: Float) {
        // Keep the speaking silhouette readable even between audio frames.
        val halfWidth = 15f + mouthOpen * 4f
        val depth = 17f + mouthOpen * 9f
        val top = mouthY - 9f
        facePath.reset()
        facePath.moveTo(-halfWidth, top + 4f)
        facePath.cubicTo(-halfWidth, top - 1f, halfWidth, top - 1f, halfWidth, top + 4f)
        facePath.cubicTo(halfWidth, top + depth + 5f, -halfWidth, top + depth + 5f, -halfWidth, top + 4f)
        facePath.close()
        facePaint.color = mouth
        canvas.drawPath(facePath, facePaint)

        tonguePath.reset()
        tonguePath.moveTo(-halfWidth * 0.8f, top + depth * 0.55f)
        tonguePath.cubicTo(
            -halfWidth * 0.55f, top + depth + 4f,
            halfWidth * 0.55f, top + depth + 4f,
            halfWidth * 0.8f, top + depth * 0.55f
        )
        tonguePath.quadTo(0f, top + depth * 0.35f, -halfWidth * 0.8f, top + depth * 0.55f)
        tonguePath.close()
        facePaint.color = tongue
        canvas.drawPath(tonguePath, facePaint)

        val marksX = when (character) {
            Character.ROBOT -> 85f
            Character.CLOUD -> 119f
            Character.SPROUT -> 97f
            Character.BIG_EARS, Character.SHIELD_DOG -> return
        }
        val marksY = mouthY - 3f
        val reach = mouthOpen * 4f
        facePaint.color = Color.rgb(255, 214, 128)
        facePaint.strokeWidth = 6f
        canvas.drawLine(marksX, marksY - 8f, marksX + 11f + reach, marksY - 17f, facePaint)
        canvas.drawLine(marksX + 3f, marksY + 2f, marksX + 19f + reach, marksY, facePaint)
        canvas.drawLine(marksX, marksY + 12f, marksX + 12f + reach, marksY + 19f, facePaint)
    }

    private fun drawEye(
        canvas: Canvas, x: Float, y: Float, radiusX: Float, radiusY: Float,
        isRobot: Boolean, blink: Float
    ) {
        facePaint.color = if (isRobot) cream else ink
        val lookX = curLookX * 0.24f
        val lookY = curLookY * 0.27f
        if (isRobot) {
            canvas.drawOval(x - radiusX, y - radiusY, x + radiusX, y + radiusY, facePaint)
        }
        if (!isRobot || blink > 0.35f) {
            val eyeX = x + lookX
            val eyeY = y + lookY
            val pupilX = if (isRobot) radiusX * 0.54f else radiusX
            val pupilY = if (isRobot) radiusY * 0.65f else radiusY
            facePaint.color = ink
            canvas.drawOval(eyeX - pupilX, eyeY - pupilY, eyeX + pupilX, eyeY + pupilY, facePaint)
            if (blink > 0.65f) {
                facePaint.color = Color.WHITE
                canvas.drawCircle(eyeX - pupilX * 0.28f, eyeY - pupilY * 0.34f, pupilX * 0.25f, facePaint)
            }
        }
    }

    private fun drawFluidRibbon(
        canvas: Canvas,
        startX: Float,
        centerY: Float,
        width: Float,
        amplitude: Float,
        phase: Float,
        cycles: Float,
        strokeW: Float,
        color: Int
    ) {
        val steps = 40
        wavePath.reset()
        for (i in 0..steps) {
            val t = i.toFloat() / steps
            val x = startX + t * width
            val env = sin(t * PI).toFloat()
            val envSmooth = env * env
            val y = centerY + sin(t * PI * 2.0 * cycles + phase).toFloat() * amplitude * envSmooth
            if (i == 0) {
                wavePath.moveTo(x, y)
            } else {
                wavePath.lineTo(x, y)
            }
        }
        fluidRibbonPaint.color = color
        fluidRibbonPaint.strokeWidth = strokeW
        canvas.drawPath(wavePath, fluidRibbonPaint)
    }
}
