package dev.handtrace.core.model

/**
 * MediaPipe hand landmark topology (21 landmarks, 5 fingers).
 *
 * Indices follow the official MediaPipe hand model:
 * ```
 *   0  wrist
 *   1  thumb CMC      5  index MCP     9  middle MCP   13  ring MCP    17  pinky MCP
 *   2  thumb MCP      6  index PIP    10  middle PIP   14  ring PIP    18  pinky PIP
 *   3  thumb IP       7  index DIP    11  middle DIP   15  ring DIP    19  pinky DIP
 *   4  thumb TIP      8  index TIP    12  middle TIP   16  ring TIP    20  pinky TIP
 * ```
 */
object HandLandmarks {
    const val COUNT = 21
    const val WRIST = 0

    const val THUMB_CMC = 1
    const val THUMB_MCP = 2
    const val THUMB_IP = 3
    const val THUMB_TIP = 4

    const val INDEX_MCP = 5
    const val INDEX_PIP = 6
    const val INDEX_DIP = 7
    const val INDEX_TIP = 8

    const val MIDDLE_MCP = 9
    const val MIDDLE_PIP = 10
    const val MIDDLE_DIP = 11
    const val MIDDLE_TIP = 12

    const val RING_MCP = 13
    const val RING_PIP = 14
    const val RING_DIP = 15
    const val RING_TIP = 16

    const val PINKY_MCP = 17
    const val PINKY_PIP = 18
    const val PINKY_DIP = 19
    const val PINKY_TIP = 20

    val TIPS = intArrayOf(THUMB_TIP, INDEX_TIP, MIDDLE_TIP, RING_TIP, PINKY_TIP)
    val MCPS = intArrayOf(THUMB_CMC, INDEX_MCP, MIDDLE_MCP, RING_MCP, PINKY_MCP)

    /** Bone connections used for the rendered skeleton. */
    val BONES: List<Pair<Int, Int>> = listOf(
        // palm arch
        WRIST to THUMB_CMC,
        WRIST to INDEX_MCP,
        WRIST to MIDDLE_MCP,
        WRIST to RING_MCP,
        WRIST to PINKY_MCP,
        INDEX_MCP to MIDDLE_MCP,
        MIDDLE_MCP to RING_MCP,
        RING_MCP to PINKY_MCP,
        // thumb
        THUMB_CMC to THUMB_MCP,
        THUMB_MCP to THUMB_IP,
        THUMB_IP to THUMB_TIP,
        // index
        INDEX_MCP to INDEX_PIP,
        INDEX_PIP to INDEX_DIP,
        INDEX_DIP to INDEX_TIP,
        // middle
        MIDDLE_MCP to MIDDLE_PIP,
        MIDDLE_PIP to MIDDLE_DIP,
        MIDDLE_DIP to MIDDLE_TIP,
        // ring
        RING_MCP to RING_PIP,
        RING_PIP to RING_DIP,
        RING_DIP to RING_TIP,
        // pinky
        PINKY_MCP to PINKY_PIP,
        PINKY_PIP to PINKY_DIP,
        PINKY_DIP to PINKY_TIP,
    )

    fun name(index: Int): String = when (index) {
        WRIST -> "wrist"
        THUMB_CMC -> "thumb_cmc"
        THUMB_MCP -> "thumb_mcp"
        THUMB_IP -> "thumb_ip"
        THUMB_TIP -> "thumb_tip"
        INDEX_MCP -> "index_mcp"
        INDEX_PIP -> "index_pip"
        INDEX_DIP -> "index_dip"
        INDEX_TIP -> "index_tip"
        MIDDLE_MCP -> "middle_mcp"
        MIDDLE_PIP -> "middle_pip"
        MIDDLE_DIP -> "middle_dip"
        MIDDLE_TIP -> "middle_tip"
        RING_MCP -> "ring_mcp"
        RING_PIP -> "ring_pip"
        RING_DIP -> "ring_dip"
        RING_TIP -> "ring_tip"
        PINKY_MCP -> "pinky_mcp"
        PINKY_PIP -> "pinky_pip"
        PINKY_DIP -> "pinky_dip"
        PINKY_TIP -> "pinky_tip"
        else -> "landmark_$index"
    }
}

/** A finger of the hand, with its landmark chain and the joint names in that chain. */
enum class Finger(val displayName: String, val chain: IntArray, val jointNames: List<String>) {
    THUMB(
        "thumb",
        intArrayOf(HandLandmarks.WRIST, HandLandmarks.THUMB_CMC, HandLandmarks.THUMB_MCP, HandLandmarks.THUMB_IP, HandLandmarks.THUMB_TIP),
        listOf("cmc", "mcp", "ip"),
    ),
    INDEX(
        "index",
        intArrayOf(HandLandmarks.WRIST, HandLandmarks.INDEX_MCP, HandLandmarks.INDEX_PIP, HandLandmarks.INDEX_DIP, HandLandmarks.INDEX_TIP),
        listOf("mcp", "pip", "dip"),
    ),
    MIDDLE(
        "middle",
        intArrayOf(HandLandmarks.WRIST, HandLandmarks.MIDDLE_MCP, HandLandmarks.MIDDLE_PIP, HandLandmarks.MIDDLE_DIP, HandLandmarks.MIDDLE_TIP),
        listOf("mcp", "pip", "dip"),
    ),
    RING(
        "ring",
        intArrayOf(HandLandmarks.WRIST, HandLandmarks.RING_MCP, HandLandmarks.RING_PIP, HandLandmarks.RING_DIP, HandLandmarks.RING_TIP),
        listOf("mcp", "pip", "dip"),
    ),
    PINKY(
        "pinky",
        intArrayOf(HandLandmarks.WRIST, HandLandmarks.PINKY_MCP, HandLandmarks.PINKY_PIP, HandLandmarks.PINKY_DIP, HandLandmarks.PINKY_TIP),
        listOf("mcp", "pip", "dip"),
    );

    val tip: Int get() = chain.last()
    val mcp: Int get() = chain[1]

    /** Landmark triplets (a, b, c) whose angle at b defines each joint of this finger. */
    fun jointTriplets(): List<Triple<String, Int, Int>> {
        // (joint name, vertex index, next index) — the previous vertex is derived from the chain.
        val out = ArrayList<Triple<String, Int, Int>>(3)
        for (j in 0 until chain.size - 2) {
            out.add(Triple(jointNames[j], chain[j + 1], chain[j + 2]))
        }
        return out
    }

    companion object {
        /** The finger a landmark belongs to; the wrist belongs to no single finger. */
        fun ofLandmark(index: Int): Finger? =
            if (index == HandLandmarks.WRIST) null else entries.firstOrNull { index in it.chain }
    }
}
