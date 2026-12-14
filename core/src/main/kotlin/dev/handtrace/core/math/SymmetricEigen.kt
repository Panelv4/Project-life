package dev.handtrace.core.math

import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Small dense symmetric eigenvalue solver (cyclic Jacobi rotations).
 *
 * HandTrace uses this for two purposes:
 *  - the 4x4 null-space problem of linear (DLT) triangulation, and
 *  - principal-axis analysis of 3D point clouds (validation studies).
 *
 * Only symmetric matrices are supported, which is all that is needed here; the
 * implementation is deterministic and allocation-light so it is safe to call once
 * per landmark per frame on an Android device.
 */
object SymmetricEigen {

    class Result(val values: DoubleArray, val vectors: Array<DoubleArray>) {
        /** Eigenvector associated with the eigenvalue closest to [target]. */
        fun vectorNearest(target: Double): DoubleArray {
            var best = 0
            var bestDelta = Double.MAX_VALUE
            for (i in values.indices) {
                val d = abs(values[i] - target)
                if (d < bestDelta) {
                    bestDelta = d
                    best = i
                }
            }
            return vectors[best]
        }

        fun smallestVector(): DoubleArray = vectorNearest(values.minOrNull() ?: 0.0)
    }

    /**
     * Decomposes a symmetric n x n matrix (row-major [a]) into A = V diag(values) V^T.
     * Eigenvalues in [values], eigenvector k in [vectors][k].
     */
    fun decompose(a: DoubleArray, n: Int, maxSweeps: Int = 60, tolerance: Double = 1e-14): Result {
        require(a.size == n * n) { "matrix size mismatch" }
        val m = a.copyOf()
        val v = Array(n) { i -> DoubleArray(n) { j -> if (i == j) 1.0 else 0.0 } }

        for (sweep in 0 until maxSweeps) {
            var off = 0.0
            for (p in 0 until n - 1) {
                for (q in p + 1 until n) off += m[p * n + q] * m[p * n + q]
            }
            if (off < tolerance) break

            for (p in 0 until n - 1) {
                for (q in p + 1 until n) {
                    val apq = m[p * n + q]
                    if (abs(apq) < 1e-300) continue
                    val app = m[p * n + p]
                    val aqq = m[q * n + q]
                    val theta = (aqq - app) / (2.0 * apq)
                    val t = if (theta >= 0) 1.0 / (theta + sqrt(1.0 + theta * theta))
                    else -1.0 / (-theta + sqrt(1.0 + theta * theta))
                    val c = 1.0 / sqrt(1.0 + t * t)
                    val s = t * c

                    // Rotate rows/cols p and q
                    for (k in 0 until n) {
                        val mkp = m[k * n + p]
                        val mkq = m[k * n + q]
                        m[k * n + p] = c * mkp - s * mkq
                        m[k * n + q] = s * mkp + c * mkq
                    }
                    for (k in 0 until n) {
                        val mpk = m[p * n + k]
                        val mqk = m[q * n + k]
                        m[p * n + k] = c * mpk - s * mqk
                        m[q * n + k] = s * mpk + c * mqk
                    }
                    for (k in 0 until n) {
                        val vkp = v[k][p]
                        val vkq = v[k][q]
                        v[k][p] = c * vkp - s * vkq
                        v[k][q] = s * vkp + c * vkq
                    }
                }
            }
        }

        val values = DoubleArray(n) { i -> m[i * n + i] }
        val vectors = Array(n) { j -> DoubleArray(n) { i -> v[i][j] } }
        return Result(values, vectors)
    }

    /** Eigenvalues only, sorted ascending. */
    fun eigenvalues(a: DoubleArray, n: Int): DoubleArray {
        val r = decompose(a, n)
        return r.values.sortedArray()
    }
}

/** Small linear-system helpers used by calibration sanity checks and fitting. */
object LinearAlgebra {

    /**
     * Solves A x = b for a square system using Gauss-Jordan elimination with partial
     * pivoting. Returns null for singular systems.
     */
    fun solve(a: Array<DoubleArray>, b: DoubleArray): DoubleArray? {
        val n = b.size
        require(a.size == n && a.all { it.size == n }) { "matrix must be square and agree with b" }
        val m = Array(n) { i -> DoubleArray(n + 1) { j -> if (j < n) a[i][j] else b[i] } }

        for (col in 0 until n) {
            var pivot = col
            for (row in col + 1 until n) {
                if (abs(m[row][col]) > abs(m[pivot][col])) pivot = row
            }
            if (abs(m[pivot][col]) < 1e-14) return null
            if (pivot != col) {
                val tmp = m[pivot]
                m[pivot] = m[col]
                m[col] = tmp
            }
            val d = m[col][col]
            for (j in col..n) m[col][j] /= d
            for (row in 0 until n) {
                if (row == col) continue
                val f = m[row][col]
                if (f == 0.0) continue
                for (j in col..n) m[row][j] -= f * m[col][j]
            }
        }
        return DoubleArray(n) { m[it][n] }
    }

    /** Ordinary least squares via normal equations, for small well-conditioned problems. */
    fun leastSquares(design: Array<DoubleArray>, targets: DoubleArray): DoubleArray? {
        val rows = design.size
        if (rows == 0) return null
        val cols = design[0].size
        val ata = Array(cols) { DoubleArray(cols) }
        val atb = DoubleArray(cols)
        for (r in 0 until rows) {
            for (i in 0 until cols) {
                atb[i] += design[r][i] * targets[r]
                for (j in 0 until cols) ata[i][j] += design[r][i] * design[r][j]
            }
        }
        return solve(ata, atb)
    }
}
