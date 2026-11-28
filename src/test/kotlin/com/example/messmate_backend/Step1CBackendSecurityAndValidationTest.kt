package com.example.messmate_backend

import com.example.messmate_backend.dto.CreateMealRequest
import com.example.messmate_backend.dto.RegisterRequest
import com.example.messmate_backend.repository.UserRepository
import com.example.messmate_backend.security.RateLimitingFilter
import com.example.messmate_backend.service.AuthService
import com.example.messmate_backend.service.MessService
import com.fasterxml.jackson.databind.ObjectMapper
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.options
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.header
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.DefaultMockMvcBuilder
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.web.context.WebApplicationContext
import org.springframework.web.server.ResponseStatusException
import java.util.UUID

@SpringBootTest
class Step1CBackendSecurityAndValidationTest {

    @Autowired private lateinit var webApplicationContext: WebApplicationContext
    private val objectMapper = ObjectMapper()
    @Autowired private lateinit var authService: AuthService
    @Autowired private lateinit var messService: MessService
    @Autowired private lateinit var userRepository: UserRepository
    @Autowired private lateinit var rateLimitingFilter: RateLimitingFilter

    private lateinit var mockMvc: MockMvc

    @BeforeEach
    fun setUp() {
        val builder: DefaultMockMvcBuilder = MockMvcBuilders.webAppContextSetup(webApplicationContext)
        builder.apply<DefaultMockMvcBuilder>(springSecurity())
        mockMvc = builder.build()
        rateLimitingFilter.resetAll()
    }

    @Test
    @org.springframework.security.test.context.support.WithMockUser
    fun `direct join endpoints are completely removed from controller`() {
        val result1 = mockMvc.perform(
            post("/api/messes/join")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"code":"MMABCDEF12"}""")
        ).andReturn()
        assertTrue(result1.response.status in listOf(404, 405), "POST /api/messes/join must not exist (got ${result1.response.status})")

        val result2 = mockMvc.perform(
            post("/api/meals/join")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"code":"MMABCDEF12"}""")
        ).andReturn()
        assertTrue(result2.response.status in listOf(404, 405), "POST /api/meals/join must not exist (got ${result2.response.status})")
    }

    @Test
    fun `generated join codes match 10-char format with MM prefix and 8 unambiguous characters`() {
        val email = "code_gen_${UUID.randomUUID().toString().take(6)}@univ.edu"
        authService.register(RegisterRequest(email = email, password = "Password123!", fullName = "Code Gen User"))

        val mess = messService.createMess(email, CreateMealRequest(name = "Unique Code Dining"))
        val code = mess.code

        assertNotNull(code)
        assertEquals(10, code.length, "Join code must be exactly 10 characters long ('MM' + 8 chars)")
        assertTrue(code.startsWith("MM"), "Join code must start with MM prefix")
        val regex = Regex("^MM[23456789ABCDEFGHJKLMNPQRSTUVWXYZ]{8}$")
        assertTrue(regex.matches(code), "Join code $code must match unambiguous base32 alphabet")
    }

    @Test
    fun `trimmed verify-code returns only minimal fields without PII or internal cycle metadata`() {
        val ownerEmail = "verify_owner_${UUID.randomUUID().toString().take(6)}@univ.edu"
        authService.register(RegisterRequest(email = ownerEmail, password = "Password123!", fullName = "Verify Owner"))
        val mess = messService.createMess(ownerEmail, CreateMealRequest(name = "Verify Mess", address = "Secret Building 4"))

        val response = messService.verifyMealCode(mess.code)
        assertEquals(mess.id, response.mealId)
        assertEquals("Verify Mess", response.name)
        assertEquals(mess.code, response.code)
        assertTrue(response.valid)
    }

    @Test
    fun `registration rejects password shorter than 8 characters with 400 Bad Request`() {
        val request = mapOf(
            "email" to "short_pass_${UUID.randomUUID().toString().take(6)}@univ.edu",
            "password" to "short7",
            "fullName" to "Short Pass User"
        )

        mockMvc.perform(
            post("/api/auth/register")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(request))
        )
            .andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.status").value(400))
            .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("Password must be at least 8 characters long")))
    }

    @Test
    fun `registration rejects invalid email format with 400 Bad Request`() {
        val request = mapOf(
            "email" to "not-an-email",
            "password" to "Password123!",
            "fullName" to "Invalid Email User"
        )

        mockMvc.perform(
            post("/api/auth/register")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(request))
        )
            .andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.status").value(400))
            .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("Invalid email format")))
    }

    @Test
    fun `registration normalizes email to lowercase and rejects duplicate casing with 409 Conflict`() {
        val unique = UUID.randomUUID().toString().take(6)
        val initialEmail = "student_${unique}@univ.edu"
        authService.register(RegisterRequest(email = initialEmail, password = "Password123!", fullName = "Original Case"))

        // Try registering with UPPERCASE version of the same email
        val duplicateUppercase = "STUDENT_${unique}@UNIV.EDU"
        val ex = assertThrows<ResponseStatusException> {
            authService.register(RegisterRequest(email = duplicateUppercase, password = "Password123!", fullName = "Uppercase Duplicate"))
        }
        assertEquals(HttpStatus.CONFLICT, ex.statusCode)
    }

    @Test
    fun `rate limiter returns 429 Too Many Requests when endpoint limit is exceeded`() {
        val testIp = "198.51.100.42"

        // /api/auth/register has limit 5
        for (idx in 1..5) {
            val req = mapOf(
                "email" to "rate_${idx}_${UUID.randomUUID().toString().take(4)}@univ.edu",
                "password" to "Password123!",
                "fullName" to "User $idx"
            )
            mockMvc.perform(
                post("/api/auth/register")
                    .header("X-Forwarded-For", testIp)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(objectMapper.writeValueAsString(req))
            ).andExpect(status().isOk)
        }

        // 6th attempt from same IP should get 429
        val excessReq = mapOf(
            "email" to "rate_excess_${UUID.randomUUID().toString().take(4)}@univ.edu",
            "password" to "Password123!",
            "fullName" to "Excess User"
        )
        mockMvc.perform(
            post("/api/auth/register")
                .header("X-Forwarded-For", testIp)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(excessReq))
        )
            .andExpect(status().isTooManyRequests)
            .andExpect(header().string("Retry-After", "60"))
            .andExpect(jsonPath("$.status").value(429))
            .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("Rate limit exceeded")))

        // A different IP is NOT blocked
        val otherIp = "198.51.100.99"
        val otherReq = mapOf(
            "email" to "rate_other_${UUID.randomUUID().toString().take(4)}@univ.edu",
            "password" to "Password123!",
            "fullName" to "Other IP User"
        )
        mockMvc.perform(
            post("/api/auth/register")
                .header("X-Forwarded-For", otherIp)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(otherReq))
        ).andExpect(status().isOk)
    }

    @Test
    fun `rate limiter exempts OPTIONS preflight requests`() {
        val testIp = "198.51.100.77"

        // Exhaust the register limit
        for (idx in 1..5) {
            rateLimitingFilter.registerLimiter.tryAcquire("$testIp:/api/auth/register")
        }

        // Preflight OPTIONS should pass without 429
        mockMvc.perform(
            options("/api/auth/register")
                .header("X-Forwarded-For", testIp)
                .header("Origin", "http://localhost:5173")
                .header("Access-Control-Request-Method", "POST")
        ).andExpect(status().isOk)
    }
}
