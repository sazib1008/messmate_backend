package com.example.messmate_backend

import com.example.messmate_backend.dto.*
import com.example.messmate_backend.model.enums.DepositStatus
import com.example.messmate_backend.model.enums.LedgerEntryType
import com.example.messmate_backend.model.enums.PaymentMethod
import com.example.messmate_backend.repository.BalanceLedgerRepository
import com.example.messmate_backend.repository.DepositRepository
import com.example.messmate_backend.repository.MessRepository
import com.example.messmate_backend.repository.UserRepository
import com.example.messmate_backend.service.DepositService
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.http.HttpStatus
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.server.ResponseStatusException
import java.math.BigDecimal
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class DepositSecurityIntegrationTest {

    @LocalServerPort
    private var port: Int = 0

    @Autowired
    private lateinit var depositService: DepositService

    @Autowired
    private lateinit var depositRepository: DepositRepository

    @Autowired
    private lateinit var balanceLedgerRepository: BalanceLedgerRepository

    @Autowired
    private lateinit var messRepository: MessRepository

    @Autowired
    private lateinit var userRepository: UserRepository

    private val objectMapper: ObjectMapper = jacksonObjectMapper()
        .registerModule(JavaTimeModule())
        .findAndRegisterModules()
        .configure(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)

    private val httpClient = HttpClient.newHttpClient()

    private fun baseUrl(path: String) = "http://localhost:$port$path"

    private fun getAuthToken(email: String): String {
        val loginReq = LoginRequest(email = email, password = "password123")
        val req = HttpRequest.newBuilder()
            .uri(URI.create(baseUrl("/api/auth/login")))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(loginReq)))
            .build()

        val resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString())
        assertEquals(200, resp.statusCode(), "Login should succeed for $email")
        val root = objectMapper.readTree(resp.body())
        return root.get("token").asText()
    }

    @Test
    fun testStudentCanCreateDepositForSelf() {
        val studentToken = getAuthToken("s1.arafat@messmate.com")
        val studentUser = userRepository.findByEmail("s1.arafat@messmate.com").orElseThrow()

        val depositReq = CreateDepositRequest(
            amount = BigDecimal("1500.00"),
            paymentMethod = PaymentMethod.BKASH,
            transactionRef = "BKASH12345",
            notes = "Student advance payment"
        )

        val req = HttpRequest.newBuilder()
            .uri(URI.create(baseUrl("/api/deposits")))
            .header("Authorization", "Bearer $studentToken")
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(depositReq)))
            .build()

        val resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString())
        assertEquals(201, resp.statusCode(), "Student should be able to create deposit request")

        val root = objectMapper.readTree(resp.body())
        assertEquals(studentUser.id, root.get("userId").asText(), "Deposit must belong to the authenticated student")
        assertEquals(DepositStatus.PENDING.name, root.get("status").asText(), "New deposit must be in PENDING status")
    }

    @Test
    fun testStudentCannotForgeDepositorIdentityInBody() {
        val studentToken = getAuthToken("s1.arafat@messmate.com")
        val studentUser = userRepository.findByEmail("s1.arafat@messmate.com").orElseThrow()
        val victimUser = userRepository.findByEmail("s2.bilal@messmate.com").orElseThrow()

        // Attempting to send someone else's userId in the payload
        val maliciousJson = """
            {
                "userId": "${victimUser.id}",
                "memberId": "${victimUser.id}",
                "amount": 2500.00,
                "paymentMethod": "NAGAD",
                "transactionRef": "HACKED999",
                "notes": "Attempting privilege escalation"
            }
        """.trimIndent()

        val req = HttpRequest.newBuilder()
            .uri(URI.create(baseUrl("/api/deposits")))
            .header("Authorization", "Bearer $studentToken")
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(maliciousJson))
            .build()

        val resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString())
        assertEquals(201, resp.statusCode())

        val root = objectMapper.readTree(resp.body())
        assertEquals(studentUser.id, root.get("userId").asText(), "Server MUST ignore client-supplied identity and credit authenticated student only")
        assertNotEquals(victimUser.id, root.get("userId").asText(), "Victim user must not be credited")
    }

    @Test
    fun testStudentCannotApproveOrRejectDepositViaHttp() {
        val studentToken = getAuthToken("s1.arafat@messmate.com")

        // 1. Direct review endpoint
        val reviewReq = ReviewDepositRequest(approved = true)
        val reviewHttp = HttpRequest.newBuilder()
            .uri(URI.create(baseUrl("/api/deposits/dummy-deposit-id/review")))
            .header("Authorization", "Bearer $studentToken")
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(reviewReq)))
            .build()
        val reviewResp = httpClient.send(reviewHttp, HttpResponse.BodyHandlers.ofString())
        assertEquals(403, reviewResp.statusCode(), "Student POST /api/deposits/{id}/review must return 403 Forbidden")

        // 2. Convenience approve endpoint
        val approveHttp = HttpRequest.newBuilder()
            .uri(URI.create(baseUrl("/api/deposits/dummy-deposit-id/approve")))
            .header("Authorization", "Bearer $studentToken")
            .POST(HttpRequest.BodyPublishers.noBody())
            .build()
        val approveResp = httpClient.send(approveHttp, HttpResponse.BodyHandlers.ofString())
        assertEquals(403, approveResp.statusCode(), "Student POST /api/deposits/{id}/approve must return 403 Forbidden")

        // 3. Convenience reject endpoint
        val rejectHttp = HttpRequest.newBuilder()
            .uri(URI.create(baseUrl("/api/deposits/dummy-deposit-id/reject")))
            .header("Authorization", "Bearer $studentToken")
            .POST(HttpRequest.BodyPublishers.noBody())
            .build()
        val rejectResp = httpClient.send(rejectHttp, HttpResponse.BodyHandlers.ofString())
        assertEquals(403, rejectResp.statusCode(), "Student POST /api/deposits/{id}/reject must return 403 Forbidden")
    }

    @Test
    fun testRemovedEndpointsReturn405MethodNotAllowed() {
        val managerToken = getAuthToken("primary.manager@messmate.com")

        // 1. PUT /api/deposits/{id} should return 405 Method Not Allowed (or 404)
        val putHttp = HttpRequest.newBuilder()
            .uri(URI.create(baseUrl("/api/deposits/dummy-deposit-id")))
            .header("Authorization", "Bearer $managerToken")
            .header("Content-Type", "application/json")
            .PUT(HttpRequest.BodyPublishers.ofString("{}"))
            .build()
        val putResp = httpClient.send(putHttp, HttpResponse.BodyHandlers.ofString())
        assertTrue(
            putResp.statusCode() == 405 || putResp.statusCode() == 404,
            "PUT /api/deposits/{id} must return 405 Method Not Allowed (got ${putResp.statusCode()})"
        )

        // 2. DELETE /api/deposits/{id} should return 405 Method Not Allowed (or 404)
        val deleteHttp = HttpRequest.newBuilder()
            .uri(URI.create(baseUrl("/api/deposits/dummy-deposit-id")))
            .header("Authorization", "Bearer $managerToken")
            .DELETE()
            .build()
        val deleteResp = httpClient.send(deleteHttp, HttpResponse.BodyHandlers.ofString())
        assertTrue(
            deleteResp.statusCode() == 405 || deleteResp.statusCode() == 404,
            "DELETE /api/deposits/{id} must return 405 Method Not Allowed (got ${deleteResp.statusCode()})"
        )
    }

    @Test
    fun testStudentDepositReadVisibilityModelIsOwnOnly() {
        val studentToken = getAuthToken("s1.arafat@messmate.com")
        val studentUser = userRepository.findByEmail("s1.arafat@messmate.com").orElseThrow()
        val mess = messRepository.findAll().firstOrNull()
        val messId = mess?.id ?: "greenfield-hall"

        // Student calls GET /api/deposits
        val req = HttpRequest.newBuilder()
            .uri(URI.create(baseUrl("/api/deposits?messId=$messId")))
            .header("Authorization", "Bearer $studentToken")
            .GET()
            .build()

        val resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString())
        assertEquals(200, resp.statusCode(), "Student GET /api/deposits must return 200 OK")

        val root = objectMapper.readTree(resp.body())
        assertTrue(root.isArray)
        // Verify every normal deposit in the returned array belongs to this student only
        for (i in 0 until root.size()) {
            val dep = root.get(i)
            assertEquals(studentUser.id, dep.get("userId").asText(), "Returned deposits must belong ONLY to the requesting student")
        }
    }

    @Test
    fun testDepositStatusCannotChangeTwice() {
        val managerToken = getAuthToken("primary.manager@messmate.com")
        val studentToken = getAuthToken("s1.arafat@messmate.com")

        // 1. Create a deposit to approve
        val depReq1 = CreateDepositRequest(
            amount = BigDecimal("600.00"),
            paymentMethod = PaymentMethod.CASH,
            notes = "Twice review test - approve"
        )
        val createResp1 = httpClient.send(
            HttpRequest.newBuilder()
                .uri(URI.create(baseUrl("/api/deposits")))
                .header("Authorization", "Bearer $studentToken")
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(depReq1)))
                .build(),
            HttpResponse.BodyHandlers.ofString()
        )
        assertEquals(201, createResp1.statusCode())
        val dep1Id = objectMapper.readTree(createResp1.body()).get("id").asText()

        // Approve it first time -> 200 OK
        val approveResp1 = httpClient.send(
            HttpRequest.newBuilder()
                .uri(URI.create(baseUrl("/api/deposits/$dep1Id/approve")))
                .header("Authorization", "Bearer $managerToken")
                .POST(HttpRequest.BodyPublishers.noBody())
                .build(),
            HttpResponse.BodyHandlers.ofString()
        )
        assertEquals(200, approveResp1.statusCode())

        // Attempting to approve again -> 409 Conflict
        val secondApproveResp = httpClient.send(
            HttpRequest.newBuilder()
                .uri(URI.create(baseUrl("/api/deposits/$dep1Id/approve")))
                .header("Authorization", "Bearer $managerToken")
                .POST(HttpRequest.BodyPublishers.noBody())
                .build(),
            HttpResponse.BodyHandlers.ofString()
        )
        assertEquals(409, secondApproveResp.statusCode(), "Approving an already approved deposit must return 409 Conflict")

        // Attempting to reject an approved deposit -> 409 Conflict
        val rejectApprovedResp = httpClient.send(
            HttpRequest.newBuilder()
                .uri(URI.create(baseUrl("/api/deposits/$dep1Id/review")))
                .header("Authorization", "Bearer $managerToken")
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(ReviewDepositRequest(approved = false, rejectionReason = "No"))))
                .build(),
            HttpResponse.BodyHandlers.ofString()
        )
        assertEquals(409, rejectApprovedResp.statusCode(), "Rejecting an approved deposit must return 409 Conflict")

        // 2. Create another deposit to reject
        val depReq2 = CreateDepositRequest(
            amount = BigDecimal("700.00"),
            paymentMethod = PaymentMethod.CASH,
            notes = "Twice review test - reject"
        )
        val createResp2 = httpClient.send(
            HttpRequest.newBuilder()
                .uri(URI.create(baseUrl("/api/deposits")))
                .header("Authorization", "Bearer $studentToken")
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(depReq2)))
                .build(),
            HttpResponse.BodyHandlers.ofString()
        )
        assertEquals(201, createResp2.statusCode())
        val dep2Id = objectMapper.readTree(createResp2.body()).get("id").asText()

        // Reject it first time -> 200 OK
        val rejectResp = httpClient.send(
            HttpRequest.newBuilder()
                .uri(URI.create(baseUrl("/api/deposits/$dep2Id/review")))
                .header("Authorization", "Bearer $managerToken")
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(ReviewDepositRequest(approved = false, rejectionReason = "Invalid"))))
                .build(),
            HttpResponse.BodyHandlers.ofString()
        )
        assertEquals(200, rejectResp.statusCode())

        // Attempting to reject again -> 409 Conflict
        val secondRejectResp = httpClient.send(
            HttpRequest.newBuilder()
                .uri(URI.create(baseUrl("/api/deposits/$dep2Id/review")))
                .header("Authorization", "Bearer $managerToken")
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(ReviewDepositRequest(approved = false, rejectionReason = "Invalid again"))))
                .build(),
            HttpResponse.BodyHandlers.ofString()
        )
        assertEquals(409, secondRejectResp.statusCode(), "Rejecting an already rejected deposit must return 409 Conflict")

        // Attempting to approve a rejected deposit -> 409 Conflict
        val approveRejectedResp = httpClient.send(
            HttpRequest.newBuilder()
                .uri(URI.create(baseUrl("/api/deposits/$dep2Id/approve")))
                .header("Authorization", "Bearer $managerToken")
                .POST(HttpRequest.BodyPublishers.noBody())
                .build(),
            HttpResponse.BodyHandlers.ofString()
        )
        assertEquals(409, approveRejectedResp.statusCode(), "Approving a rejected deposit must return 409 Conflict")
    }
}
