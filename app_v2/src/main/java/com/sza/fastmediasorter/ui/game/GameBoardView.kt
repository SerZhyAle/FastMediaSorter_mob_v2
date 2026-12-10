package com.sza.fastmediasorter.ui.game

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.os.SystemClock
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewConfiguration
import androidx.annotation.ColorRes
import androidx.core.content.ContextCompat
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.domain.game.GameDirection
import com.sza.fastmediasorter.domain.game.GameMode
import com.sza.fastmediasorter.ui.game.helpers.GameBoardActorCell
import com.sza.fastmediasorter.ui.game.helpers.GameBoardActorTransition
import com.sza.fastmediasorter.ui.game.helpers.GameBoardBaseCell
import com.sza.fastmediasorter.ui.game.helpers.GameBoardDefeatConnection
import com.sza.fastmediasorter.ui.game.helpers.GameBoardHighlightCell
import com.sza.fastmediasorter.ui.game.helpers.GameBoardRenderState
import com.sza.fastmediasorter.ui.game.helpers.GameBoardScale
import com.sza.fastmediasorter.ui.game.helpers.GameBoardTheme
import com.sza.fastmediasorter.ui.game.helpers.GameScalingManager
import timber.log.Timber
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

class GameBoardView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    var onSwipeDirection: ((GameDirection) -> Unit)? = null
    var onTapDirection: ((GameDirection) -> Unit)? = null

    private val scalingManager = GameScalingManager()
    private var renderState: GameBoardRenderState? = null
    // S0804: cached skin; recomputed only when the render state's mode changes.
    private var theme: GameBoardTheme = GameBoardTheme.forMode(context, GameMode.CLASSIC)
    private var themedMode: GameMode = GameMode.CLASSIC
    private var renderedLevelNumber: Int? = null
    private var renderedIntroHighlightKey: Int? = null
    private var introHighlightUntilMs: Long = 0L
    private var animatedTurnKey: Int? = null
    private var actorAnimationUntilMs: Long = 0L
    private var animatedTargets: Set<Int> = emptySet()
    private var defeatHighlights: List<GameBoardHighlightCell> = emptyList()
    private var tapCandidate = false
    private var downX = 0f
    private var downY = 0f
    private val tapSlop = ViewConfiguration.get(context).scaledTouchSlop

    private val cellRect = RectF()
    private val boardRect = RectF()
    private val actorPath = Path()
    private val floorPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = boardColor(R.color.game_floor) }
    private val wallPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = boardColor(R.color.game_wall) }
    private val exitPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = boardColor(R.color.game_exit)
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    // S0993: solid exit fill for the contrast skin; colour set from the theme in applyTheme.
    private val exitFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val playerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = boardColor(R.color.game_player) }
    private val kryvavitsaPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = boardColor(R.color.game_kryvavitsa) }
    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = boardColor(R.color.game_shadow) }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = boardColor(R.color.game_border)
        style = Paint.Style.STROKE
    }
    private val defeatPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = boardColor(R.color.game_defeat)
        strokeCap = Paint.Cap.ROUND
        style = Paint.Style.STROKE
    }
    private val startHighlightFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = boardColor(R.color.game_start_highlight_fill)
        style = Paint.Style.FILL
    }
    private val startHighlightStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = boardColor(R.color.game_start_highlight_stroke)
        style = Paint.Style.STROKE
    }
    private val defeatHighlightFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = boardColor(R.color.game_defeat_highlight_fill)
        style = Paint.Style.FILL
    }
    private val defeatHighlightStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = boardColor(R.color.game_defeat_highlight_stroke)
        style = Paint.Style.STROKE
    }
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = boardColor(R.color.game_grid)
        style = Paint.Style.STROKE
        strokeWidth = 1f
    }
    // S0993: start-of-level guide arrow; amber reads over every skin's floor/wall/exit.
    private val guideArrowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = boardColor(R.color.game_guide_arrow)
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val scaleGestureDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                val changed = scalingManager.zoomBy(detector.scaleFactor)
                if (changed) invalidate()
                return changed
            }
        }
    )

    private val gestureDetector = GestureDetector(
        context,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(event: MotionEvent): Boolean = true

            override fun onScroll(
                firstEvent: MotionEvent?,
                currentEvent: MotionEvent,
                distanceX: Float,
                distanceY: Float
            ): Boolean {
                val currentRenderState = renderState ?: return false
                if (!currentRenderState.isLargeBoard || scaleGestureDetector.isInProgress) return false
                val changed = scalingManager.panBy(-distanceX, -distanceY)
                if (changed) invalidate()
                return changed
            }

            override fun onFling(
                firstEvent: MotionEvent?,
                currentEvent: MotionEvent,
                velocityX: Float,
                velocityY: Float
            ): Boolean {
                if (firstEvent == null || scalingManager.isViewportTransformed()) return false
                val direction = directionFromVelocity(velocityX, velocityY) ?: return false
                onSwipeDirection?.invoke(direction)
                return true
            }
        }
    )

    init {
        isFocusable = true
        isClickable = true
    }

    fun setRenderState(nextRenderState: GameBoardRenderState?) {
        val nextMode = nextRenderState?.mode
        if (nextMode != null && nextMode != themedMode) {
            applyTheme(nextMode)
        }
        if (nextRenderState?.levelNumber != renderedLevelNumber) {
            scalingManager.reset()
            renderedLevelNumber = nextRenderState?.levelNumber
        }
        val nextIntroKey = nextRenderState?.introHighlightKey
        if (nextIntroKey != null && nextIntroKey != renderedIntroHighlightKey) {
            renderedIntroHighlightKey = nextIntroKey
            introHighlightUntilMs = SystemClock.uptimeMillis() + START_HIGHLIGHT_MS
        } else if (nextIntroKey == null) {
            renderedIntroHighlightKey = null
            introHighlightUntilMs = 0L
        }
        if (nextRenderState == null) {
            animatedTurnKey = null
            actorAnimationUntilMs = 0L
        } else if (nextRenderState.actorTransitions.isNotEmpty() && nextRenderState.turnKey != animatedTurnKey) {
            animatedTurnKey = nextRenderState.turnKey
            actorAnimationUntilMs = SystemClock.uptimeMillis() + ACTOR_ANIMATION_MS
        }
        // Derived here, once per state, because onDraw runs every frame of the move animation.
        animatedTargets = nextRenderState?.let { state ->
            state.actorTransitions.mapTo(HashSet()) { it.toRow * state.boardWidth + it.toColumn }
        } ?: emptySet()
        defeatHighlights = nextRenderState?.defeatConnection?.let { connection ->
            listOf(
                GameBoardHighlightCell(connection.playerRow, connection.playerColumn),
                GameBoardHighlightCell(connection.enemyRow, connection.enemyColumn)
            ).distinct()
        } ?: emptyList()
        renderState = nextRenderState
        contentDescription = nextRenderState?.contentDescription
        invalidate()
    }

    private fun computeScale(state: GameBoardRenderState): GameBoardScale {
        // Sized from the unframed cell, which is never smaller than the drawn one, so the frame always fits.
        scalingManager.framePx = borderWidth(
            min(width / state.boardWidth.toFloat(), height / state.boardHeight.toFloat())
        )
        return scalingManager.compute(width, height, state.boardWidth, state.boardHeight, state.isLargeBoard)
    }

    private fun borderWidth(cellSize: Float): Float = max(MIN_BORDER_WIDTH, cellSize * BORDER_WIDTH_FACTOR)

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val currentRenderState = renderState ?: return
        val scale = computeScale(currentRenderState)
        if (scale == GameBoardScale.EMPTY) return

        val animating = SystemClock.uptimeMillis() < actorAnimationUntilMs &&
            currentRenderState.actorTransitions.isNotEmpty()
        val boardWidth = currentRenderState.boardWidth

        currentRenderState.cells.forEach { cell ->
            val left = scale.offsetX + cell.column * scale.cellSize
            val top = scale.offsetY + cell.row * scale.cellSize
            cellRect.set(left, top, left + scale.cellSize, top + scale.cellSize)
            if (cell.baseCell == GameBoardBaseCell.EXIT) {
                if (theme.filledExitColor != null) {
                    // S0993: contrast skin - exit is a solid colour block, not a framed square / door.
                    canvas.drawRect(cellRect, exitFillPaint)
                } else {
                    canvas.drawRect(cellRect, floorPaint)
                    val door = theme.doorDrawable
                    if (door != null) drawActorDrawable(canvas, cellRect, door) else drawExit(canvas, cellRect)
                }
            } else {
                canvas.drawRect(cellRect, paintFor(cell.baseCell))
            }
            canvas.drawRect(cellRect, gridPaint)
            // Suppress the static sprite on a cell an actor is sliding onto, so only the moving copy shows.
            cell.actorCell?.let { actorCell ->
                if (!animating || (cell.row * boardWidth + cell.column) !in animatedTargets) {
                    drawActor(canvas, cellRect, actorCell)
                }
            }
        }
        if (animating) {
            drawAnimatedActors(canvas, scale, currentRenderState)
        }
        drawIntroHighlights(canvas, scale, currentRenderState)
        drawGuideArrow(canvas, scale, currentRenderState)
        if (currentRenderState.defeatConnection != null) drawDefeatHighlights(canvas, scale)
        drawBoardBorder(canvas, scale, currentRenderState)
        currentRenderState.defeatConnection?.let { connection -> drawDefeatConnection(canvas, scale, connection) }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        trackTapCandidate(event)
        val scaleHandled = scaleGestureDetector.onTouchEvent(event)
        val gestureHandled = gestureDetector.onTouchEvent(event)
        if (event.actionMasked == MotionEvent.ACTION_UP) {
            val tapDirection = if (tapCandidate && !scaleGestureDetector.isInProgress) {
                directionFromTap(event.x, event.y)
            } else {
                null
            }
            performClick()
            tapDirection?.let { direction ->
                onTapDirection?.invoke(direction)
                return true
            }
        }
        return scaleHandled || gestureHandled || true
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        val direction = directionFromKeyCode(keyCode)
        if (direction != null) {
            onSwipeDirection?.invoke(direction)
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    private fun directionFromKeyCode(keyCode: Int): GameDirection? = when (keyCode) {
        KeyEvent.KEYCODE_DPAD_UP -> GameDirection.UP
        KeyEvent.KEYCODE_DPAD_DOWN -> GameDirection.DOWN
        KeyEvent.KEYCODE_DPAD_LEFT -> GameDirection.LEFT
        KeyEvent.KEYCODE_DPAD_RIGHT -> GameDirection.RIGHT
        else -> null
    }

    private fun boardColor(@ColorRes colorRes: Int): Int = ContextCompat.getColor(context, colorRes)

    private fun paintFor(baseCell: GameBoardBaseCell): Paint = when (baseCell) {
        GameBoardBaseCell.FLOOR -> floorPaint
        GameBoardBaseCell.WALL -> wallPaint
        GameBoardBaseCell.EXIT -> exitPaint
    }

    // S0993: actor fill colour for the contrast skin; inherits the classic primitive hues.
    private fun paintForActor(actorCell: GameBoardActorCell): Paint = when (actorCell) {
        GameBoardActorCell.PLAYER -> playerPaint
        GameBoardActorCell.KRYVAVITSA -> kryvavitsaPaint
        GameBoardActorCell.SHADOW -> shadowPaint
    }

    private fun drawActor(canvas: Canvas, bounds: RectF, actorCell: GameBoardActorCell) {
        if (theme.filledActors) {
            // S0993: contrast skin - actor fills the cell (minus a small inset so the grid stays visible),
            // inheriting the existing actor hue. Solid blocks read on small screens where primitives blur.
            val inset = bounds.width() * FILLED_ACTOR_INSET
            cellRect.set(bounds.left + inset, bounds.top + inset, bounds.right - inset, bounds.bottom - inset)
            canvas.drawRect(cellRect, paintForActor(actorCell))
            return
        }
        val drawable = when (actorCell) {
            GameBoardActorCell.PLAYER -> theme.playerDrawable
            GameBoardActorCell.KRYVAVITSA -> theme.kryvavitsaDrawable
            GameBoardActorCell.SHADOW -> theme.shadowDrawable
        }
        if (drawable != null) {
            drawActorDrawable(canvas, bounds, drawable)
            return
        }
        val centerX = bounds.centerX()
        val centerY = bounds.centerY()
        // Star/triangle have less visual mass than a filled disc, so they get a larger radius to fill the cell.
        val circleRadius = bounds.width() * CIRCLE_RADIUS_FACTOR
        val polygonRadius = bounds.width() * POLYGON_RADIUS_FACTOR
        when (actorCell) {
            GameBoardActorCell.PLAYER -> drawStar(canvas, centerX, centerY, polygonRadius, playerPaint)
            GameBoardActorCell.KRYVAVITSA -> drawTriangle(canvas, centerX, centerY, polygonRadius, kryvavitsaPaint)
            GameBoardActorCell.SHADOW -> canvas.drawCircle(centerX, centerY, circleRadius, shadowPaint)
        }
    }

    private fun drawActorDrawable(canvas: Canvas, bounds: RectF, drawable: Drawable) {
        val inset = bounds.width() * ACTOR_DRAWABLE_INSET
        drawable.setBounds(
            (bounds.left + inset).toInt(),
            (bounds.top + inset).toInt(),
            (bounds.right - inset).toInt(),
            (bounds.bottom - inset).toInt()
        )
        drawable.draw(canvas)
    }

    private fun applyTheme(mode: GameMode) {
        theme = GameBoardTheme.forMode(context, mode)
        floorPaint.color = theme.floorColor
        wallPaint.color = theme.wallColor
        theme.filledExitColor?.let { exitFillPaint.color = it }
        themedMode = mode
    }

    private fun drawAnimatedActors(canvas: Canvas, scale: GameBoardScale, renderState: GameBoardRenderState) {
        val remaining = (actorAnimationUntilMs - SystemClock.uptimeMillis()).toFloat()
        val rawProgress = (1f - remaining / ACTOR_ANIMATION_MS.toFloat()).coerceIn(0f, 1f)
        // S0993: contrast skin quantizes the slide into discrete frames so an identical cube reads directionally.
        val progress = if (theme.steppedMove) floor(rawProgress * STEP_FRAMES) / STEP_FRAMES else rawProgress
        // Stomp: a single up-then-down hop over the step reads as a heavy march instead of a glide.
        val bob = if (theme.stomp) -(sin(progress * PI).toFloat()) * scale.cellSize * STOMP_BOB_FACTOR else 0f
        renderState.actorTransitions.forEach { transition ->
            if (theme.steppedMove && rawProgress < GHOST_UNTIL) {
                drawSourceGhost(canvas, scale, transition)
            }
            val column = transition.fromColumn + (transition.toColumn - transition.fromColumn) * progress
            val row = transition.fromRow + (transition.toRow - transition.fromRow) * progress
            val left = scale.offsetX + column * scale.cellSize
            val top = scale.offsetY + row * scale.cellSize + bob
            cellRect.set(left, top, left + scale.cellSize, top + scale.cellSize)
            drawActor(canvas, cellRect, transition.actorCell)
        }
        postInvalidateOnAnimation()
    }

    // S0993: a fading copy at the source cell early in the step makes "who moved from where" legible.
    private fun drawSourceGhost(canvas: Canvas, scale: GameBoardScale, transition: GameBoardActorTransition) {
        val left = scale.offsetX + transition.fromColumn * scale.cellSize
        val top = scale.offsetY + transition.fromRow * scale.cellSize
        cellRect.set(left, top, left + scale.cellSize, top + scale.cellSize)
        val paint = paintForActor(transition.actorCell)
        val fullAlpha = paint.alpha
        paint.alpha = GHOST_ALPHA
        drawActor(canvas, cellRect, transition.actorCell)
        paint.alpha = fullAlpha
    }

    private fun drawExit(canvas: Canvas, bounds: RectF) {
        // Wider walls than the grid lines: scaled stroke plus a fixed +2px so the square reads as a frame.
        val wallWidth = max(MIN_EXIT_WALL_WIDTH, bounds.width() * EXIT_WALL_WIDTH_FACTOR) + 2f
        exitPaint.strokeWidth = wallWidth
        val inset = wallWidth / 2f + bounds.width() * EXIT_INSET_FACTOR
        val left = bounds.left + inset
        val top = bounds.top + inset
        val right = bounds.right - inset
        val bottom = bounds.bottom - inset
        canvas.drawRect(left, top, right, bottom, exitPaint)
        canvas.drawLine(left, top, right, bottom, exitPaint)
        canvas.drawLine(right, top, left, bottom, exitPaint)
    }

    private fun drawTriangle(canvas: Canvas, centerX: Float, centerY: Float, radius: Float, paint: Paint) {
        actorPath.reset()
        for (vertex in 0 until 3) {
            val angle = -PI / 2 + vertex * (2 * PI / 3)
            val x = centerX + radius * cos(angle).toFloat()
            val y = centerY + radius * sin(angle).toFloat()
            if (vertex == 0) actorPath.moveTo(x, y) else actorPath.lineTo(x, y)
        }
        actorPath.close()
        canvas.drawPath(actorPath, paint)
    }

    private fun drawStar(canvas: Canvas, centerX: Float, centerY: Float, radius: Float, paint: Paint) {
        val innerRadius = radius * STAR_INNER_RADIUS_FACTOR
        actorPath.reset()
        for (point in 0 until 10) {
            val pointRadius = if (point % 2 == 0) radius else innerRadius
            val angle = -PI / 2 + point * (PI / 5)
            val x = centerX + pointRadius * cos(angle).toFloat()
            val y = centerY + pointRadius * sin(angle).toFloat()
            if (point == 0) actorPath.moveTo(x, y) else actorPath.lineTo(x, y)
        }
        actorPath.close()
        canvas.drawPath(actorPath, paint)
    }

    private fun drawIntroHighlights(canvas: Canvas, scale: GameBoardScale, renderState: GameBoardRenderState) {
        if (SystemClock.uptimeMillis() >= introHighlightUntilMs) return
        drawCellHighlights(
            canvas,
            scale,
            renderState.startHighlights,
            startHighlightFillPaint,
            startHighlightStrokePaint
        )
        postInvalidateOnAnimation()
    }

    private fun drawDefeatHighlights(canvas: Canvas, scale: GameBoardScale) {
        drawCellHighlights(
            canvas,
            scale,
            defeatHighlights,
            defeatHighlightFillPaint,
            defeatHighlightStrokePaint
        )
    }

    private fun drawCellHighlights(
        canvas: Canvas,
        scale: GameBoardScale,
        highlights: List<GameBoardHighlightCell>,
        fillPaint: Paint,
        strokePaint: Paint
    ) {
        strokePaint.strokeWidth = max(MIN_HIGHLIGHT_WIDTH, scale.cellSize * HIGHLIGHT_WIDTH_FACTOR)
        highlights.forEach { highlight ->
            val left = scale.offsetX + highlight.column * scale.cellSize
            val top = scale.offsetY + highlight.row * scale.cellSize
            cellRect.set(left, top, left + scale.cellSize, top + scale.cellSize)
            canvas.drawRoundRect(cellRect, scale.cellSize * 0.12f, scale.cellSize * 0.12f, fillPaint)
            canvas.drawRoundRect(cellRect, scale.cellSize * 0.12f, scale.cellSize * 0.12f, strokePaint)
        }
    }

    private fun drawBoardBorder(canvas: Canvas, scale: GameBoardScale, renderState: GameBoardRenderState) {
        borderPaint.strokeWidth = borderWidth(scale.cellSize)
        val halfStroke = borderPaint.strokeWidth / 2f
        // The whole stroke sits outside the cells; drawn inside, it made the outer row and column narrower.
        boardRect.set(
            scale.offsetX - halfStroke,
            scale.offsetY - halfStroke,
            scale.offsetX + renderState.boardWidth * scale.cellSize + halfStroke,
            scale.offsetY + renderState.boardHeight * scale.cellSize + halfStroke
        )
        canvas.drawRect(boardRect, borderPaint)
    }

    // S0993: player -> nearest-exit arrow, shown only inside the start-highlight window, in every mode.
    private fun drawGuideArrow(canvas: Canvas, scale: GameBoardScale, renderState: GameBoardRenderState) {
        if (SystemClock.uptimeMillis() >= introHighlightUntilMs) return
        val arrow = renderState.guideArrow ?: return
        val startX = scale.offsetX + (arrow.fromColumn + CELL_CENTER) * scale.cellSize
        val startY = scale.offsetY + (arrow.fromRow + CELL_CENTER) * scale.cellSize
        val endX = scale.offsetX + (arrow.toColumn + CELL_CENTER) * scale.cellSize
        val endY = scale.offsetY + (arrow.toRow + CELL_CENTER) * scale.cellSize
        val dx = endX - startX
        val dy = endY - startY
        // Player already standing on the exit - no direction to point at.
        if (dx == 0f && dy == 0f) return
        guideArrowPaint.strokeWidth = max(MIN_ARROW_WIDTH, scale.cellSize * ARROW_WIDTH_FACTOR)
        canvas.drawLine(startX, startY, endX, endY, guideArrowPaint)
        val angle = atan2(dy, dx)
        val headLength = scale.cellSize * ARROW_HEAD_FACTOR
        val backAngle = angle + PI.toFloat()
        val leftAngle = backAngle - ARROW_HEAD_ANGLE
        val rightAngle = backAngle + ARROW_HEAD_ANGLE
        val leftX = endX + headLength * cos(leftAngle)
        val leftY = endY + headLength * sin(leftAngle)
        val rightX = endX + headLength * cos(rightAngle)
        val rightY = endY + headLength * sin(rightAngle)
        canvas.drawLine(endX, endY, leftX, leftY, guideArrowPaint)
        canvas.drawLine(endX, endY, rightX, rightY, guideArrowPaint)
        postInvalidateOnAnimation()
    }

    private fun drawDefeatConnection(canvas: Canvas, scale: GameBoardScale, connection: GameBoardDefeatConnection) {
        defeatPaint.strokeWidth = max(MIN_DEFEAT_WIDTH, scale.cellSize * DEFEAT_WIDTH_FACTOR)
        val playerCenterX = scale.offsetX + (connection.playerColumn + 0.5f) * scale.cellSize
        val playerCenterY = scale.offsetY + (connection.playerRow + 0.5f) * scale.cellSize
        val enemyCenterX = scale.offsetX + (connection.enemyColumn + 0.5f) * scale.cellSize
        val enemyCenterY = scale.offsetY + (connection.enemyRow + 0.5f) * scale.cellSize
        if (playerCenterX == enemyCenterX && playerCenterY == enemyCenterY) {
            canvas.drawCircle(playerCenterX, playerCenterY, scale.cellSize * 0.46f, defeatPaint)
        } else {
            canvas.drawLine(playerCenterX, playerCenterY, enemyCenterX, enemyCenterY, defeatPaint)
        }
    }

    private fun trackTapCandidate(event: MotionEvent) {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x
                downY = event.y
                tapCandidate = true
            }
            MotionEvent.ACTION_POINTER_DOWN,
            MotionEvent.ACTION_CANCEL -> tapCandidate = false
            MotionEvent.ACTION_MOVE -> {
                if (abs(event.x - downX) > tapSlop || abs(event.y - downY) > tapSlop) {
                    tapCandidate = false
                }
            }
        }
    }

    private fun directionFromTap(x: Float, y: Float): GameDirection? {
        val currentRenderState = renderState ?: return null
        val scale = computeScale(currentRenderState)
        if (scale == GameBoardScale.EMPTY) return null

        val boardLeft = scale.offsetX
        val boardTop = scale.offsetY
        val boardRight = boardLeft + currentRenderState.boardWidth * scale.cellSize
        val boardBottom = boardTop + currentRenderState.boardHeight * scale.cellSize
        if (x < boardLeft || x > boardRight || y < boardTop || y > boardBottom) return null

        val playerCenterX = boardLeft + (currentRenderState.playerColumn + 0.5f) * scale.cellSize
        val playerCenterY = boardTop + (currentRenderState.playerRow + 0.5f) * scale.cellSize
        val deltaX = x - playerCenterX
        val deltaY = y - playerCenterY
        if (abs(deltaX) < scale.cellSize * MIN_TAP_VECTOR_FACTOR &&
            abs(deltaY) < scale.cellSize * MIN_TAP_VECTOR_FACTOR) {
            return null
        }

        return if (abs(deltaY) >= abs(deltaX)) {
            if (deltaY < 0f) GameDirection.UP else GameDirection.DOWN
        } else {
            if (deltaX < 0f) GameDirection.LEFT else GameDirection.RIGHT
        }
    }

    private fun directionFromVelocity(velocityX: Float, velocityY: Float): GameDirection? {
        if (abs(velocityX) < FLING_THRESHOLD && abs(velocityY) < FLING_THRESHOLD) return null
        return if (abs(velocityX) > abs(velocityY)) {
            if (velocityX > 0f) GameDirection.RIGHT else GameDirection.LEFT
        } else {
            if (velocityY > 0f) GameDirection.DOWN else GameDirection.UP
        }
    }

    companion object {
        private const val FLING_THRESHOLD = 500f
        private const val MIN_BORDER_WIDTH = 6f
        private const val BORDER_WIDTH_FACTOR = 0.08f
        private const val MIN_DEFEAT_WIDTH = 5f
        private const val DEFEAT_WIDTH_FACTOR = 0.10f
        private const val MIN_HIGHLIGHT_WIDTH = 4f
        private const val HIGHLIGHT_WIDTH_FACTOR = 0.07f
        private const val MIN_TAP_VECTOR_FACTOR = 0.18f
        private const val START_HIGHLIGHT_MS = 1_000L
        private const val ACTOR_ANIMATION_MS = 200L
        private const val MIN_EXIT_WALL_WIDTH = 3f
        private const val EXIT_WALL_WIDTH_FACTOR = 0.07f
        private const val EXIT_INSET_FACTOR = 0.12f
        private const val STAR_INNER_RADIUS_FACTOR = 0.4f
        private const val CIRCLE_RADIUS_FACTOR = 0.34f
        private const val POLYGON_RADIUS_FACTOR = 0.5f
        private const val ACTOR_DRAWABLE_INSET = 0.06f
        private const val STOMP_BOB_FACTOR = 0.16f
        // S0993: contrast skin - solid cube inset, stepped-move frame count, source-ghost window/alpha.
        private const val FILLED_ACTOR_INSET = 0.1f
        private const val STEP_FRAMES = 4f
        private const val GHOST_UNTIL = 0.5f
        private const val GHOST_ALPHA = 90
        // S0993: start-of-level guide arrow (all modes) - head angle/length, shaft width.
        private const val ARROW_HEAD_ANGLE = 0.5f
        private const val ARROW_HEAD_FACTOR = 0.45f
        private const val ARROW_WIDTH_FACTOR = 0.12f
        private const val MIN_ARROW_WIDTH = 5f
        private const val CELL_CENTER = 0.5f
    }
}
