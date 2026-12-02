package com.example.warzone

import android.app.Activity
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.opengl.Matrix
import android.os.Bundle
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

/** Posisi UI yang dipakai bersama oleh HudView (gambar) dan GameSurfaceView (sentuhan). */
object Ui {
    fun fireX(w: Int, d: Float) = w - 100f * d
    fun fireY(h: Int, d: Float) = h - 90f * d
    fun fireR(d: Float) = 52f * d
}

class Actor(var x: Float, var z: Float, var hp: Float, var yaw: Float = 0f)

class Building(
    val x: Float, val z: Float, val hw: Float, val hd: Float, val h: Float,
    val r: Float, val g: Float, val b: Float
)

/** Logika game murni (tanpa OpenGL). Dijalankan dari GL thread; input ditulis dari main thread. */
class Game {

    // ---- Input (main thread -> GL thread) ----
    @Volatile var stickActive = false
    @Volatile var stickOx = 0f
    @Volatile var stickOy = 0f
    @Volatile var stickDx = 0f
    @Volatile var stickDy = 0f
    @Volatile var joyMax = 100f
    @Volatile var firing = false
    @Volatile var restartRequested = false
    private var lookAccX = 0f
    private var lookAccY = 0f

    @Synchronized fun addLook(dx: Float, dy: Float) {
        lookAccX += dx; lookAccY += dy
    }

    @Synchronized private fun takeLook(out: FloatArray) {
        out[0] = lookAccX; out[1] = lookAccY
        lookAccX = 0f; lookAccY = 0f
    }

    // ---- State (dibaca HUD, jadi volatile) ----
    @Volatile var hp = 100f
    @Volatile var score = 0
    @Volatile var wave = 1
    @Volatile var gameOver = false
    @Volatile var gameOverAtMs = 0L

    val buildings = ArrayList<Building>()
    val enemies = ArrayList<Actor>()
    val player = Actor(0f, 0f, 100f)
    var yaw = 0f
    var pitch = 0.15f

    // Tracer peluru: dari (0..2) ke (3..5), tampil singkat
    val tracer = FloatArray(6)
    var tracerT = 0f

    private var cooldown = 0f
    private var spawnTimer = 1f
    private var kills = 0
    private val tmp = FloatArray(2)
    private val cam = FloatArray(6)

    companion object {
        const val PLAYER_SPEED = 6f
        const val WORLD_LIMIT = 100f
    }

    init {
        buildWorld()
        reset()
    }

    private fun buildWorld() {
        val rnd = Random(42)
        for (gx in -4..4) {
            for (gz in -4..4) {
                if (gx == 0 && gz == 0) continue // plaza kosong di tengah
                val hw = 5f + rnd.nextFloat() * 3f
                val hd = 5f + rnd.nextFloat() * 3f
                val h = 8f + rnd.nextFloat() * 37f
                val shade = 0.35f + rnd.nextFloat() * 0.35f
                buildings.add(
                    Building(gx * 26f, gz * 26f, hw, hd, h, shade * 0.95f, shade, shade * 1.1f)
                )
            }
        }
    }

    fun reset() {
        player.x = 0f; player.z = 0f
        yaw = 0f; pitch = 0.15f
        hp = 100f; score = 0; wave = 1; kills = 0
        enemies.clear()
        gameOver = false
        cooldown = 0f
        spawnTimer = 1f
        tracerT = 0f
    }

    // ------------------------------------------------------------------ update

    fun update(dt: Float) {
        if (tracerT > 0f) tracerT -= dt
        if (restartRequested) {
            restartRequested = false
            reset()
            return
        }
        if (gameOver) return

        // Kamera / bidik
        takeLook(tmp)
        yaw -= tmp[0] * 0.005f
        pitch = (pitch - tmp[1] * 0.005f).coerceIn(-0.6f, 0.7f)

        // Gerak pemain relatif arah kamera
        if (stickActive) {
            var sx = stickDx / joyMax
            var sy = -stickDy / joyMax
            val len = hypot(sx, sy)
            if (len > 1f) { sx /= len; sy /= len }
            val fx = sin(yaw); val fz = cos(yaw)
            val rx = -cos(yaw); val rz = sin(yaw)
            player.x += (fx * sy + rx * sx) * PLAYER_SPEED * dt
            player.z += (fz * sy + rz * sx) * PLAYER_SPEED * dt
        }
        player.yaw = yaw
        clampAndCollide(player, 0.6f)

        // Tembak
        cooldown -= dt
        if (firing && cooldown <= 0f) {
            cooldown = 0.12f
            shoot()
        }

        // Spawn musuh
        spawnTimer -= dt
        if (spawnTimer <= 0f) {
            spawnTimer = max(0.5f, 2.2f - wave * 0.15f)
            if (enemies.size < 12 + wave * 2) spawnEnemy()
        }

        // Musuh mengejar
        val spd = min(3f + wave * 0.35f, 6.5f)
        for (e in enemies) {
            val dx = player.x - e.x
            val dz = player.z - e.z
            val d = hypot(dx, dz)
            if (d > 0.001f) {
                e.x += dx / d * spd * dt
                e.z += dz / d * spd * dt
                e.yaw = atan2(dx, dz)
            }
            clampAndCollide(e, 0.5f)
            if (d < 1.4f) hp -= 15f * dt
        }

        if (hp <= 0f) {
            hp = 0f
            gameOver = true
            gameOverAtMs = System.currentTimeMillis()
        }
    }

    // ------------------------------------------------------------------ menembak (hitscan)

    private fun shoot() {
        camera(cam)
        val ox = cam[0]; val oy = cam[1]; val oz = cam[2]
        val dx = cam[3]; val dy = cam[4]; val dz = cam[5]

        var tWall = 120f
        if (dy < -0.001f) tWall = min(tWall, -oy / dy) // tanah
        for (b in buildings) {
            val t = rayBox(ox, oy, oz, dx, dy, dz, b)
            if (t > 0f && t < tWall) tWall = t
        }

        var best: Actor? = null
        var bestT = tWall
        for (e in enemies) {
            val cx = e.x - ox
            val cy = 1.0f - oy
            val cz = e.z - oz
            val t = cx * dx + cy * dy + cz * dz
            if (t < 0f || t >= bestT) continue
            val d2 = cx * cx + cy * cy + cz * cz - t * t
            if (d2 <= 0.81f) { best = e; bestT = t }
        }

        if (best != null) {
            best.hp -= 1f
            if (best.hp <= 0f) {
                enemies.remove(best)
                score += 10
                kills++
                if (kills >= 8) { kills = 0; wave++ }
            }
        }

        // Tracer dari moncong senjata ke titik tumbukan
        val s = sin(yaw); val c = cos(yaw)
        tracer[0] = player.x + 0.35f * c + 0.9f * s
        tracer[1] = 1.3f
        tracer[2] = player.z - 0.35f * s + 0.9f * c
        tracer[3] = ox + dx * bestT
        tracer[4] = oy + dy * bestT
        tracer[5] = oz + dz * bestT
        tracerT = 0.06f
    }

    private fun rayBox(
        ox: Float, oy: Float, oz: Float, dx: Float, dy: Float, dz: Float, b: Building
    ): Float {
        var t0 = 0f
        var t1 = Float.MAX_VALUE

        // X
        if (abs(dx) < 1e-6f) {
            if (ox < b.x - b.hw || ox > b.x + b.hw) return -1f
        } else {
            var a = (b.x - b.hw - ox) / dx
            var c = (b.x + b.hw - ox) / dx
            if (a > c) { val t = a; a = c; c = t }
            t0 = max(t0, a); t1 = min(t1, c)
            if (t0 > t1) return -1f
        }
        // Y
        if (abs(dy) < 1e-6f) {
            if (oy < 0f || oy > b.h) return -1f
        } else {
            var a = (0f - oy) / dy
            var c = (b.h - oy) / dy
            if (a > c) { val t = a; a = c; c = t }
            t0 = max(t0, a); t1 = min(t1, c)
            if (t0 > t1) return -1f
        }
        // Z
        if (abs(dz) < 1e-6f) {
            if (oz < b.z - b.hd || oz > b.z + b.hd) return -1f
        } else {
            var a = (b.z - b.hd - oz) / dz
            var c = (b.z + b.hd - oz) / dz
            if (a > c) { val t = a; a = c; c = t }
            t0 = max(t0, a); t1 = min(t1, c)
            if (t0 > t1) return -1f
        }
        return if (t0 > 0f) t0 else -1f
    }

    // ------------------------------------------------------------------ dunia

    private fun spawnEnemy() {
        repeat(30) {
            val ang = Random.nextFloat() * 2f * PI.toFloat()
            val dist = 30f + Random.nextFloat() * 20f
            val x = (player.x + sin(ang) * dist).coerceIn(-98f, 98f)
            val z = (player.z + cos(ang) * dist).coerceIn(-98f, 98f)
            if (!insideBuilding(x, 0.5f, z, 1.5f)) {
                enemies.add(Actor(x, z, 2f))
                return
            }
        }
    }

    private fun insideBuilding(x: Float, y: Float, z: Float, m: Float): Boolean {
        for (b in buildings) {
            if (y < b.h && abs(x - b.x) < b.hw + m && abs(z - b.z) < b.hd + m) return true
        }
        return false
    }

    private fun clampAndCollide(a: Actor, r: Float) {
        a.x = a.x.coerceIn(-WORLD_LIMIT, WORLD_LIMIT)
        a.z = a.z.coerceIn(-WORLD_LIMIT, WORLD_LIMIT)
        for (b in buildings) {
            val cx = a.x.coerceIn(b.x - b.hw, b.x + b.hw)
            val cz = a.z.coerceIn(b.z - b.hd, b.z + b.hd)
            val dx = a.x - cx
            val dz = a.z - cz
            val d2 = dx * dx + dz * dz
            if (d2 < r * r) {
                if (d2 > 1e-8f) {
                    val d = sqrt(d2)
                    a.x = cx + dx / d * r
                    a.z = cz + dz / d * r
                } else {
                    a.x = b.x + b.hw + r // kasus langka: tepat di dalam
                }
            }
        }
    }

    /** Isi out = [camX, camY, camZ, fwdX, fwdY, fwdZ]. Kamera third-person di balik bahu kanan. */
    fun camera(out: FloatArray) {
        val cp = cos(pitch)
        val fx = sin(yaw) * cp
        val fy = sin(pitch)
        val fz = cos(yaw) * cp
        val rx = -cos(yaw)
        val rz = sin(yaw)
        var dist = 5f
        var cx = 0f
        var cy = 0f
        var cz = 0f
        while (true) {
            cx = player.x - fx * dist + rx * 0.9f
            cy = max(1.6f - fy * dist + 0.3f, 0.5f)
            cz = player.z - fz * dist + rz * 0.9f
            if (dist <= 1.2f || !insideBuilding(cx, cy, cz, 0.4f)) break
            dist -= 0.4f // dekatkan kamera kalau menembus gedung
        }
        out[0] = cx; out[1] = cy; out[2] = cz
        out[3] = fx; out[4] = fy; out[5] = fz
    }
}

class GameRenderer(private val game: Game) : GLSurfaceView.Renderer {

    private var program = 0
    private var aPos = 0
    private var aNormal = 0
    private var uMvp = 0
    private var uModel = 0
    private var uRot = 0
    private var uColor = 0
    private var uUnlit = 0
    private var uWindows = 0

    private val proj = FloatArray(16)
    private val view = FloatArray(16)
    private val vp = FloatArray(16)
    private val model = FloatArray(16)
    private val mvp = FloatArray(16)
    private val rot = FloatArray(16)
    private val cam = FloatArray(6)

    private lateinit var cube: FloatBuffer
    private var last = 0L

    private companion object {
        const val RAD2DEG = 57.29578f

        const val VERTEX = """
            uniform mat4 uMVP;
            uniform mat4 uModel;
            uniform mat4 uRot;
            attribute vec3 aPos;
            attribute vec3 aNormal;
            varying float vLight;
            varying float vFog;
            varying float vSide;
            varying vec3 vWorld;
            void main() {
                vec3 n = normalize((uRot * vec4(aNormal, 0.0)).xyz);
                vLight = max(dot(n, normalize(vec3(0.4, 0.8, 0.3))), 0.0);
                vSide = step(abs(n.y), 0.5);
                vWorld = (uModel * vec4(aPos, 1.0)).xyz;
                gl_Position = uMVP * vec4(aPos, 1.0);
                vFog = clamp(gl_Position.w / 140.0, 0.0, 1.0);
            }
        """

        const val FRAGMENT = """
            #ifdef GL_FRAGMENT_PRECISION_HIGH
            precision highp float;
            #else
            precision mediump float;
            #endif
            uniform vec3 uColor;
            uniform float uUnlit;
            uniform float uWindows;
            varying float vLight;
            varying float vFog;
            varying float vSide;
            varying vec3 vWorld;
            void main() {
                vec3 base = uColor;
                if (uWindows > 0.5 && vSide > 0.5 && vWorld.y > 1.5) {
                    vec2 uv = vec2((vWorld.x + vWorld.z) / 3.0, vWorld.y / 3.5);
                    vec2 id = floor(uv);
                    vec2 f = fract(uv);
                    float w = step(0.2, f.x) * step(f.x, 0.8) * step(0.25, f.y) * step(f.y, 0.75);
                    float r = fract(sin(dot(id, vec2(12.9898, 78.233))) * 43758.5453);
                    vec3 glass = mix(vec3(0.10, 0.17, 0.26), vec3(0.45, 0.62, 0.78), step(0.8, r));
                    base = mix(base, glass, w);
                }
                float l = mix(0.4 + 0.6 * vLight, 1.0, uUnlit);
                vec3 c = base * l;
                vec3 fogColor = vec3(0.53, 0.71, 0.90);
                gl_FragColor = vec4(mix(c, fogColor, vFog * vFog), 1.0);
            }
        """
    }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        GLES20.glClearColor(0.53f, 0.71f, 0.90f, 1f)
        GLES20.glEnable(GLES20.GL_DEPTH_TEST)
        GLES20.glEnable(GLES20.GL_CULL_FACE)

        val vs = compile(GLES20.GL_VERTEX_SHADER, VERTEX)
        val fs = compile(GLES20.GL_FRAGMENT_SHADER, FRAGMENT)
        program = GLES20.glCreateProgram()
        GLES20.glAttachShader(program, vs)
        GLES20.glAttachShader(program, fs)
        GLES20.glLinkProgram(program)
        val st = IntArray(1)
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, st, 0)
        if (st[0] == 0) {
            throw RuntimeException("Link error: " + GLES20.glGetProgramInfoLog(program))
        }

        aPos = GLES20.glGetAttribLocation(program, "aPos")
        aNormal = GLES20.glGetAttribLocation(program, "aNormal")
        uMvp = GLES20.glGetUniformLocation(program, "uMVP")
        uModel = GLES20.glGetUniformLocation(program, "uModel")
        uRot = GLES20.glGetUniformLocation(program, "uRot")
        uColor = GLES20.glGetUniformLocation(program, "uColor")
        uUnlit = GLES20.glGetUniformLocation(program, "uUnlit")
        uWindows = GLES20.glGetUniformLocation(program, "uWindows")

        cube = buildCube()
        last = System.nanoTime()
    }

    override fun onSurfaceChanged(gl: GL10?, w: Int, h: Int) {
        GLES20.glViewport(0, 0, w, h)
        Matrix.perspectiveM(proj, 0, 65f, w.toFloat() / h.toFloat(), 0.3f, 300f)
    }

    override fun onDrawFrame(gl: GL10?) {
        val now = System.nanoTime()
        val dt = min((now - last) / 1_000_000_000f, 0.05f)
        last = now
        game.update(dt)

        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT or GLES20.GL_DEPTH_BUFFER_BIT)
        GLES20.glUseProgram(program)

        game.camera(cam)
        Matrix.setLookAtM(
            view, 0,
            cam[0], cam[1], cam[2],
            cam[0] + cam[3], cam[1] + cam[4], cam[2] + cam[5],
            0f, 1f, 0f
        )
        Matrix.multiplyMM(vp, 0, proj, 0, view, 0)

        GLES20.glEnableVertexAttribArray(aPos)
        GLES20.glEnableVertexAttribArray(aNormal)
        cube.position(0)
        GLES20.glVertexAttribPointer(aPos, 3, GLES20.GL_FLOAT, false, 24, cube)
        cube.position(3)
        GLES20.glVertexAttribPointer(aNormal, 3, GLES20.GL_FLOAT, false, 24, cube)

        // Tanah & plaza
        drawBox(0f, -0.1f, 0f, 0f, 0f, 260f, 0.2f, 260f, 0.17f, 0.18f, 0.19f)
        drawBox(0f, 0.06f, 0f, 0f, 0f, 22f, 0.12f, 22f, 0.45f, 0.45f, 0.42f)

        // Gedung + trotoar
        for (b in game.buildings) {
            drawBox(b.x, 0.1f, b.z, 0f, 0f, 2f * b.hw + 2.5f, 0.2f, 2f * b.hd + 2.5f, 0.55f, 0.55f, 0.52f)
            drawBox(b.x, b.h / 2f, b.z, 0f, 0f, 2f * b.hw, b.h, 2f * b.hd, b.r, b.g, b.b, 0f, 1f)
        }

        // Musuh
        for (e in game.enemies) {
            drawSoldier(e.x, e.z, e.yaw, 0.70f, 0.15f, 0.12f)
        }

        // Pemain
        drawSoldier(game.player.x, game.player.z, game.player.yaw, 0.20f, 0.45f, 0.25f)

        // Tracer peluru
        if (game.tracerT > 0f) {
            val t = game.tracer
            val dx = t[3] - t[0]
            val dy = t[4] - t[1]
            val dz = t[5] - t[2]
            val len = sqrt(dx * dx + dy * dy + dz * dz)
            if (len > 0.01f) {
                val yawDeg = atan2(dx, dz) * RAD2DEG
                val pitchDeg = asin(dy / len) * RAD2DEG
                drawBox(
                    (t[0] + t[3]) / 2f, (t[1] + t[4]) / 2f, (t[2] + t[5]) / 2f,
                    yawDeg, -pitchDeg, 0.06f, 0.06f, len, 1f, 0.9f, 0.4f, 1f
                )
            }
        }
    }

    // ------------------------------------------------------------------ helper

    private fun drawSoldier(x: Float, z: Float, yaw: Float, r: Float, g: Float, b: Float) {
        val yd = yaw * RAD2DEG
        drawBox(x, 0.8f, z, yd, 0f, 0.8f, 1.6f, 0.5f, r, g, b)           // badan
        drawBox(x, 1.85f, z, yd, 0f, 0.4f, 0.4f, 0.4f, 0.9f, 0.72f, 0.57f) // kepala
        val s = sin(yaw)
        val c = cos(yaw)
        // senjata: offset lokal (0.35, ., 0.5) diputar ke arah hadap
        drawBox(
            x + 0.35f * c + 0.5f * s, 1.2f, z - 0.35f * s + 0.5f * c,
            yd, 0f, 0.15f, 0.15f, 0.9f, 0.1f, 0.1f, 0.1f
        )
    }

    private fun drawBox(
        x: Float, y: Float, z: Float,
        yawDeg: Float, rotXDeg: Float,
        sx: Float, sy: Float, sz: Float,
        r: Float, g: Float, b: Float,
        unlit: Float = 0f, windows: Float = 0f
    ) {
        Matrix.setIdentityM(model, 0)
        Matrix.translateM(model, 0, x, y, z)
        Matrix.rotateM(model, 0, yawDeg, 0f, 1f, 0f)
        if (rotXDeg != 0f) Matrix.rotateM(model, 0, rotXDeg, 1f, 0f, 0f)
        Matrix.scaleM(model, 0, sx, sy, sz)

        Matrix.setRotateM(rot, 0, yawDeg, 0f, 1f, 0f)
        if (rotXDeg != 0f) Matrix.rotateM(rot, 0, rotXDeg, 1f, 0f, 0f)

        Matrix.multiplyMM(mvp, 0, vp, 0, model, 0)

        GLES20.glUniformMatrix4fv(uMvp, 1, false, mvp, 0)
        GLES20.glUniformMatrix4fv(uModel, 1, false, model, 0)
        GLES20.glUniformMatrix4fv(uRot, 1, false, rot, 0)
        GLES20.glUniform3f(uColor, r, g, b)
        GLES20.glUniform1f(uUnlit, unlit)
        GLES20.glUniform1f(uWindows, windows)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLES, 0, 36)
    }

    private fun compile(type: Int, src: String): Int {
        val s = GLES20.glCreateShader(type)
        GLES20.glShaderSource(s, src)
        GLES20.glCompileShader(s)
        val st = IntArray(1)
        GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, st, 0)
        if (st[0] == 0) {
            val log = GLES20.glGetShaderInfoLog(s)
            GLES20.glDeleteShader(s)
            throw RuntimeException("Shader error: $log")
        }
        return s
    }

    /** Kubus unit (-0.5..0.5), 36 vertex, tiap vertex = posisi(3) + normal(3). */
    private fun buildCube(): FloatBuffer {
        val faces = arrayOf(
            floatArrayOf(0f, 0f, 1f, -.5f, -.5f, .5f, .5f, -.5f, .5f, .5f, .5f, .5f, -.5f, .5f, .5f),
            floatArrayOf(0f, 0f, -1f, .5f, -.5f, -.5f, -.5f, -.5f, -.5f, -.5f, .5f, -.5f, .5f, .5f, -.5f),
            floatArrayOf(1f, 0f, 0f, .5f, -.5f, .5f, .5f, -.5f, -.5f, .5f, .5f, -.5f, .5f, .5f, .5f),
            floatArrayOf(-1f, 0f, 0f, -.5f, -.5f, -.5f, -.5f, -.5f, .5f, -.5f, .5f, .5f, -.5f, .5f, -.5f),
            floatArrayOf(0f, 1f, 0f, -.5f, .5f, .5f, .5f, .5f, .5f, .5f, .5f, -.5f, -.5f, .5f, -.5f),
            floatArrayOf(0f, -1f, 0f, -.5f, -.5f, -.5f, .5f, -.5f, -.5f, .5f, -.5f, .5f, -.5f, -.5f, .5f)
        )
        val order = intArrayOf(0, 1, 2, 0, 2, 3)
        val buf = ByteBuffer.allocateDirect(36 * 6 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        for (f in faces) {
            for (i in order) {
                // layout face: [nx, ny, nz, c0x, c0y, c0z, c1x, ...]
                buf.put(f[3 + i * 3]).put(f[4 + i * 3]).put(f[5 + i * 3]) // posisi
                buf.put(f[0]).put(f[1]).put(f[2])                         // normal
            }
        }
        buf.position(0)
        return buf
    }
}

class GameSurfaceView(context: Context, private val game: Game) : GLSurfaceView(context) {

    private val density = resources.displayMetrics.density
    private var stickId = -1
    private var lookId = -1
    private var fireId = -1
    private var lastLx = 0f
    private var lastLy = 0f

    init {
        setEGLContextClientVersion(2)
        setRenderer(GameRenderer(game))
        game.joyMax = 60f * density
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                if (game.gameOver) {
                    if (System.currentTimeMillis() - game.gameOverAtMs > 600) {
                        game.restartRequested = true
                    }
                    return true
                }
                val i = event.actionIndex
                val id = event.getPointerId(i)
                val x = event.getX(i)
                val y = event.getY(i)
                if (x < width / 2f) {
                    if (stickId == -1) {
                        stickId = id
                        game.stickOx = x; game.stickOy = y
                        game.stickDx = 0f; game.stickDy = 0f
                        game.stickActive = true
                    }
                } else {
                    val fx = Ui.fireX(width, density)
                    val fy = Ui.fireY(height, density)
                    if (hypot(x - fx, y - fy) < Ui.fireR(density) * 1.2f) {
                        if (fireId == -1) {
                            fireId = id
                            game.firing = true
                        }
                    } else if (lookId == -1) {
                        lookId = id
                        lastLx = x; lastLy = y
                    }
                }
            }

            MotionEvent.ACTION_MOVE -> {
                for (i in 0 until event.pointerCount) {
                    val id = event.getPointerId(i)
                    val x = event.getX(i)
                    val y = event.getY(i)
                    if (id == stickId) {
                        game.stickDx = x - game.stickOx
                        game.stickDy = y - game.stickOy
                    } else if (id == lookId) {
                        game.addLook(x - lastLx, y - lastLy)
                        lastLx = x; lastLy = y
                    }
                }
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                val id = event.getPointerId(event.actionIndex)
                if (id == stickId) releaseStick()
                if (id == lookId) lookId = -1
                if (id == fireId) { fireId = -1; game.firing = false }
            }

            MotionEvent.ACTION_CANCEL -> {
                releaseStick()
                lookId = -1
                fireId = -1
                game.firing = false
            }
        }
        return true
    }

    private fun releaseStick() {
        stickId = -1
        game.stickActive = false
        game.stickDx = 0f
        game.stickDy = 0f
    }
}

class HudView(context: Context, private val game: Game) : View(context) {

    private val d = resources.displayMetrics.density

    private val cross = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE; strokeWidth = 2f * d
    }
    private val joyBase = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(90, 255, 255, 255); style = Paint.Style.STROKE; strokeWidth = 3f * d
    }
    private val joyKnob = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(120, 255, 255, 255) }
    private val fireIdle = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(110, 220, 60, 50) }
    private val fireDown = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(200, 255, 90, 70) }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE; textSize = 18f * d
        setShadowLayer(3f * d, 0f, 0f, Color.BLACK)
    }
    private val center = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE; textAlign = Paint.Align.CENTER
        setShadowLayer(3f * d, 0f, 0f, Color.BLACK)
    }
    private val hpBg = Paint().apply { color = Color.argb(120, 0, 0, 0) }
    private val hpFg = Paint().apply { color = Color.rgb(220, 70, 60) }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val cx = w / 2f
        val cy = h / 2f

        // Crosshair
        val gap = 6f * d
        val len = 12f * d
        canvas.drawLine(cx - gap - len, cy, cx - gap, cy, cross)
        canvas.drawLine(cx + gap, cy, cx + gap + len, cy, cross)
        canvas.drawLine(cx, cy - gap - len, cx, cy - gap, cross)
        canvas.drawLine(cx, cy + gap, cx, cy + gap + len, cross)

        // Joystick
        if (game.stickActive) {
            val max = game.joyMax
            val ox = game.stickOx
            val oy = game.stickOy
            canvas.drawCircle(ox, oy, max, joyBase)
            val dx = game.stickDx
            val dy = game.stickDy
            val l = hypot(dx, dy)
            val k = if (l > max) max / l else 1f
            canvas.drawCircle(ox + dx * k, oy + dy * k, max * 0.4f, joyKnob)
        }

        // Tombol tembak
        val fx = Ui.fireX(width, d)
        val fy = Ui.fireY(height, d)
        canvas.drawCircle(fx, fy, Ui.fireR(d), if (game.firing) fireDown else fireIdle)
        center.textSize = 14f * d
        canvas.drawText("TEMBAK", fx, fy + 5f * d, center)

        // HUD
        val pad = 16f * d
        canvas.drawText("Skor: ${game.score}   Wave: ${game.wave}", pad, pad + text.textSize, text)
        val bw = 160f * d
        val bh = 12f * d
        val bx = w - bw - pad
        canvas.drawRect(bx, pad, bx + bw, pad + bh, hpBg)
        canvas.drawRect(bx, pad, bx + bw * (game.hp / 100f).coerceIn(0f, 1f), pad + bh, hpFg)

        if (game.gameOver) {
            canvas.drawColor(Color.argb(150, 0, 0, 0))
            center.textSize = 40f * d
            canvas.drawText("GAME OVER", cx, cy - 10f * d, center)
            center.textSize = 18f * d
            canvas.drawText("Skor akhir: ${game.score}  -  sentuh untuk main lagi", cx, cy + 30f * d, center)
        }

        postInvalidateOnAnimation()
    }
}

class MainActivity : Activity() {

    private lateinit var glView: GameSurfaceView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val game = Game()
        glView = GameSurfaceView(this, game)
        val root = FrameLayout(this)
        root.addView(glView)
        root.addView(HudView(this, game))
        setContentView(root)
    }

    override fun onResume() {
        super.onResume()
        glView.onResume()
    }

    override fun onPause() {
        glView.onPause()
        super.onPause()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = (
                View.SYSTEM_UI_FLAG_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                    or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                )
        }
    }
}
