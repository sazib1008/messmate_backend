package com.example.messmate_backend.security

import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.beans.factory.annotation.Value
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.stereotype.Component
import org.springframework.web.filter.OncePerRequestFilter
import java.util.ArrayDeque
import java.util.concurrent.ConcurrentHashMap

class SlidingWindowRateLimiter(
    val maxRequests: Int,
    val windowSeconds: Long = 60
) {
    private val requests = ConcurrentHashMap<String, ArrayDeque<Long>>()

    fun tryAcquire(key: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        val cutoff = nowMs - (windowSeconds * 1000)
        val timestamps = requests.computeIfAbsent(key) { ArrayDeque() }
        synchronized(timestamps) {
            while (timestamps.isNotEmpty() && timestamps.peekFirst() < cutoff) {
                timestamps.pollFirst()
            }
            return if (timestamps.size < maxRequests) {
                timestamps.addLast(nowMs)
                true
            } else {
                false
            }
        }
    }

    fun clear() {
        requests.clear()
    }
}

@Component
class RateLimitingFilter(
    @Value("\${rate-limit.register.max-requests:5}") private val registerMax: Int,
    @Value("\${rate-limit.login.max-requests:10}") private val loginMax: Int,
    @Value("\${rate-limit.verify.max-requests:10}") private val verifyMax: Int,
    @Value("\${rate-limit.join.max-requests:10}") private val joinMax: Int,
    @Value("\${rate-limit.window-seconds:60}") private val windowSec: Long
) : OncePerRequestFilter() {

    val registerLimiter = SlidingWindowRateLimiter(maxRequests = registerMax, windowSeconds = windowSec)
    val loginLimiter = SlidingWindowRateLimiter(maxRequests = loginMax, windowSeconds = windowSec)
    val verifyCodeLimiter = SlidingWindowRateLimiter(maxRequests = verifyMax, windowSeconds = windowSec)
    val joinRequestLimiter = SlidingWindowRateLimiter(maxRequests = joinMax, windowSeconds = windowSec)

    fun resetAll() {
        registerLimiter.clear()
        loginLimiter.clear()
        verifyCodeLimiter.clear()
        joinRequestLimiter.clear()
    }

    override fun doFilterInternal(
        request: HttpServletRequest,
        response: HttpServletResponse,
        filterChain: FilterChain
    ) {
        if ("OPTIONS".equals(request.method, ignoreCase = true)) {
            filterChain.doFilter(request, response)
            return
        }

        val clientIp = extractClientIp(request)
        val path = request.requestURI
        val method = request.method

        if (method.equals("POST", ignoreCase = true)) {
            val limiter = when {
                path == "/api/auth/register" -> registerLimiter
                path == "/api/auth/login" -> loginLimiter
                path == "/api/meals/verify-code" || path == "/api/messes/verify-code" -> verifyCodeLimiter
                path == "/api/meals/join-request" || path == "/api/messes/join-request" -> joinRequestLimiter
                else -> null
            }

            if (limiter != null) {
                val key = "$clientIp:$path"
                if (!limiter.tryAcquire(key)) {
                    response.status = HttpStatus.TOO_MANY_REQUESTS.value()
                    response.contentType = MediaType.APPLICATION_JSON_VALUE
                    response.setHeader("Retry-After", "60")
                    response.writer.write(
                        """{"status":429,"error":"TOO_MANY_REQUESTS","message":"Rate limit exceeded. Try again in 60 seconds."}"""
                    )
                    return
                }
            }
        }

        filterChain.doFilter(request, response)
    }

    private fun extractClientIp(request: HttpServletRequest): String {
        val cfConnectingIp = request.getHeader("CF-Connecting-IP")?.trim()
        if (!cfConnectingIp.isNullOrBlank()) {
            return cfConnectingIp
        }
        val xForwardedFor = request.getHeader("X-Forwarded-For")
        if (!xForwardedFor.isNullOrBlank()) {
            val firstIp = xForwardedFor.split(",").firstOrNull()?.trim()
            if (!firstIp.isNullOrBlank()) {
                return firstIp
            }
        }
        return request.remoteAddr ?: "unknown"
    }
}
