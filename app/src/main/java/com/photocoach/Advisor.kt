package com.photocoach

import android.graphics.PointF
import android.graphics.RectF
import kotlin.math.abs
import kotlin.math.hypot

enum class Scene(val label: String) {
    PERSON("Portrait"), ANIMAL("Animal"), PLANT("Flower / Plant / Tree"),
    LANDSCAPE("Landscape"), FOOD("Food"), ARCHITECTURE("Architecture"), OBJECT("Object / General")
}

/** Colour "science": simple, tuned grade applied to the saved photo. */
data class Grade(
    val name: String, val saturation: Float, val contrast: Float,
    val warmth: Float, val brightness: Float
)

/** labels = ML Kit labels with confidence; box = subject box, normalised 0..1 in upright image. */
data class Analysis(val labels: List<Pair<String, Float>>, val box: RectF?, val luma: Float)

data class Advice(
    val scene: Scene,
    val framing: List<String>,
    val target: PointF?,
    val shutterSec: Double,   // preferred shutter for this subject
    val ev: Float,            // exposure bias in stops
    val grade: Grade,
    val lowLight: Boolean
)

object Advisor {
    private val keywords: Map<Scene, Set<String>> = mapOf(
        Scene.PERSON to setOf("person", "face", "smile", "selfie", "skin", "hair", "beard", "eyebrow",
            "forehead", "cheek", "lip", "chin", "nose", "eye", "child", "toddler", "baby", "girl", "boy",
            "facial expression", "hairstyle", "crowd", "bride", "groom", "wedding", "dress", "fashion"),
        Scene.ANIMAL to setOf("dog", "cat", "bird", "horse", "fish", "insect", "butterfly", "pet", "animal",
            "wildlife", "mammal", "reptile", "rabbit", "cattle", "cow", "sheep", "deer", "lion", "tiger",
            "elephant", "bear", "monkey", "snake", "puppy", "kitten", "bee", "duck", "owl", "parrot",
            "carnivore", "fur", "whiskers", "snout", "paw"),
        Scene.PLANT to setOf("flower", "plant", "tree", "leaf", "petal", "grass", "garden", "bouquet", "rose",
            "tulip", "forest", "branch", "flora", "shrub", "flowering plant", "houseplant", "woody plant",
            "blossom", "sunflower", "lily", "orchid", "daisy", "cactus", "succulent", "moss", "bush",
            "palm tree", "vegetation"),
        Scene.LANDSCAPE to setOf("sky", "mountain", "cloud", "sea", "ocean", "beach", "lake", "river", "sunset",
            "sunrise", "horizon", "waterfall", "nature", "landscape", "hill", "valley", "field", "desert",
            "snow", "coast", "sand", "water", "wave", "natural landscape", "highland", "glacier", "cliff",
            "dusk", "dawn", "meadow", "atmosphere"),
        Scene.FOOD to setOf("food", "dish", "meal", "cuisine", "dessert", "fruit", "vegetable", "drink",
            "coffee", "cake", "pizza", "bread", "ingredient", "recipe", "tableware", "breakfast", "salad",
            "burger", "baking", "snack", "produce", "beverage", "cup"),
        Scene.ARCHITECTURE to setOf("building", "architecture", "skyscraper", "city", "tower", "house",
            "bridge", "church", "temple", "castle", "facade", "window", "door", "urban area", "street",
            "monument", "landmark", "tourist attraction", "metropolis", "roof", "interior design", "room",
            "furniture", "wall")
    )

    private fun classify(labels: List<Pair<String, Float>>): Scene {
        val score = mutableMapOf<Scene, Float>()
        for ((raw, conf) in labels) {
            val l = raw.lowercase()
            for ((scene, set) in keywords) if (l in set) {
                val w = if (scene == Scene.PERSON) 1.3f else 1f   // people matter most
                score[scene] = (score[scene] ?: 0f) + conf * w
            }
        }
        val best = score.maxByOrNull { it.value }
        return if (best == null || best.value < 0.5f) Scene.OBJECT else best.key
    }

    fun advise(a: Analysis): Advice {
        val scene = classify(a.labels)
        val low = a.luma < 50f

        val (shutter, ev, grade) = when (scene) {
            Scene.PERSON -> Triple(1 / 250.0, 0.3f, Grade("Soft Skin", 0.95f, 1.05f, 0.04f, 0.02f))
            Scene.ANIMAL -> Triple(1 / 500.0, 0.0f, Grade("Natural Fur", 1.08f, 1.10f, 0.02f, 0f))
            Scene.PLANT -> Triple(1 / 250.0, 0.0f, Grade("Vivid Bloom", 1.25f, 1.08f, 0f, 0f))
            Scene.LANDSCAPE -> Triple(1 / 125.0, -0.3f, Grade("Rich Scenic", 1.15f, 1.15f, 0.03f, 0f))
            Scene.FOOD -> Triple(1 / 125.0, 0.3f, Grade("Fresh Food", 1.15f, 1.05f, 0.06f, 0.02f))
            Scene.ARCHITECTURE -> Triple(1 / 250.0, 0f, Grade("Clean Lines", 1.0f, 1.12f, -0.02f, 0f))
            Scene.OBJECT -> Triple(1 / 125.0, 0f, Grade("Neutral Pop", 1.08f, 1.08f, 0f, 0f))
        }

        val tips = mutableListOf<String>()
        var target: PointF? = null
        val box = a.box

        if (box != null) {
            val cx = box.centerX(); val cy = box.centerY()
            val candidates = when (scene) {
                Scene.ARCHITECTURE -> listOf(PointF(0.5f, 0.5f))
                Scene.PERSON, Scene.ANIMAL -> listOf(PointF(1 / 3f, 1 / 3f), PointF(2 / 3f, 1 / 3f))
                else -> listOf(PointF(1 / 3f, 1 / 3f), PointF(2 / 3f, 1 / 3f),
                    PointF(1 / 3f, 2 / 3f), PointF(2 / 3f, 2 / 3f))
            }
            target = candidates.minByOrNull { hypot(it.x - cx, it.y - cy) }!!
            val area = box.width() * box.height()
            when {
                area < 0.06f -> tips += "Move closer – subject is small in the frame"
                area > 0.65f -> tips += "Step back a little – give the subject breathing room"
            }
            val dx = target.x - cx; val dy = target.y - cy
            if (abs(dx) > 0.06f) tips += "Pan camera ${if (dx > 0) "left" else "right"}"
            if (abs(dy) > 0.06f) tips += "Tilt camera ${if (dy > 0) "up" else "down"}"
            if (tips.none { it.startsWith("Pan") || it.startsWith("Tilt") }) tips += "Great framing ✓"
        }

        tips += when (scene) {
            Scene.PERSON -> "Eyes on the upper third line, leave headroom, shoot at eye level"
            Scene.ANIMAL -> "Get to its eye level, focus on the eye, leave space it looks into"
            Scene.PLANT -> "Get low and close, use side light, keep the background clean"
            Scene.LANDSCAPE -> "Put horizon on a third line, keep it level, add foreground interest"
            Scene.FOOD -> "Shoot 45° or top-down near window light"
            Scene.ARCHITECTURE -> "Keep verticals straight, look for symmetry and leading lines"
            Scene.OBJECT -> "Simplify the background, use soft side light"
        }
        if (low) tips += "Low light: hold steady or use a tripod"

        return Advice(scene, tips, target, shutter, ev, grade, low)
    }
}
