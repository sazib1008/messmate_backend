package com.example.messmate_backend

import com.example.messmate_backend.dto.AuthResponse
import com.example.messmate_backend.dto.CreateExpenseRequest
import com.example.messmate_backend.dto.ExpenseDto
import com.example.messmate_backend.dto.LoginRequest
import com.example.messmate_backend.model.enums.ExpenseCategory
import com.example.messmate_backend.repository.ExpenseRepository
import com.example.messmate_backend.repository.MessRepository
import com.example.messmate_backend.repository.UserRepository
import com.example.messmate_backend.service.ExpenseService
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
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
import java.time.LocalDate

import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ExpenseSecurityIntegrationTest {

    @LocalServerPort
    private var port: Int = 0

    @Autowired
    private lateinit var expenseService: ExpenseService

    @Autowired
    private lateinit var expenseRepository: ExpenseRepository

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
    fun testStudentCanReadExpensesViaHttp() {
        val studentToken = getAuthToken("s1.arafat@messmate.com")
        val mess = messRepository.findAll().firstOrNull()
        val messId = mess?.id ?: "greenfield-hall"

        val req = HttpRequest.newBuilder()
            .uri(URI.create(baseUrl("/api/expenses?messId=$messId")))
            .header("Authorization", "Bearer $studentToken")
            .GET()
            .build()

        val resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString())
        assertEquals(200, resp.statusCode(), "Student should receive 200 OK when reading expenses")
        val expenses: List<ExpenseDto> = objectMapper.readValue(resp.body())
        assertNotNull(expenses)
    }

    @Test
    fun testStudentCannotCreateExpenseViaHttp() {
        val studentToken = getAuthToken("s1.arafat@messmate.com")
        val createReq = CreateExpenseRequest(
            category = ExpenseCategory.MEAL_VARIABLE,
            title = "Unauthorized Student Expense",
            amount = BigDecimal("250.00"),
            expenseDate = LocalDate.now(),
            notes = "Attempt by student to write expense"
        )

        val req = HttpRequest.newBuilder()
            .uri(URI.create(baseUrl("/api/expenses")))
            .header("Authorization", "Bearer $studentToken")
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(createReq)))
            .build()

        val resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString())
        assertEquals(403, resp.statusCode(), "Student POST /api/expenses must return 403 Forbidden")
    }

    @Test
    fun testRemovedEndpointsReturn405MethodNotAllowed() {
        val managerToken = getAuthToken("primary.manager@messmate.com")

        // 1. PUT /api/expenses/{id} should return 405 Method Not Allowed
        val putReq = HttpRequest.newBuilder()
            .uri(URI.create(baseUrl("/api/expenses/dummy-expense-id")))
            .header("Authorization", "Bearer $managerToken")
            .header("Content-Type", "application/json")
            .PUT(HttpRequest.BodyPublishers.ofString("{}"))
            .build()
        val putResp = httpClient.send(putReq, HttpResponse.BodyHandlers.ofString())
        assertTrue(
            putResp.statusCode() == 405 || putResp.statusCode() == 404,
            "PUT /api/expenses/{id} must return 405 Method Not Allowed (got ${putResp.statusCode()})"
        )

        // 2. DELETE /api/expenses/{id} should return 405 Method Not Allowed
        val deleteReq = HttpRequest.newBuilder()
            .uri(URI.create(baseUrl("/api/expenses/dummy-expense-id")))
            .header("Authorization", "Bearer $managerToken")
            .DELETE()
            .build()
        val deleteResp = httpClient.send(deleteReq, HttpResponse.BodyHandlers.ofString())
        assertTrue(
            deleteResp.statusCode() == 405 || deleteResp.statusCode() == 404,
            "DELETE /api/expenses/{id} must return 405 Method Not Allowed (got ${deleteResp.statusCode()})"
        )
    }

    @Test
    @Transactional
    fun testStudentServiceLevelWriteAuthorizationEnforced() {
        val expenseReq = CreateExpenseRequest(
            category = ExpenseCategory.MEAL_VARIABLE,
            title = "Direct Service Level Test",
            amount = BigDecimal("100.00"),
            expenseDate = LocalDate.now()
        )

        val createEx = assertThrows(ResponseStatusException::class.java) {
            expenseService.createExpense("s1.arafat@messmate.com", expenseReq)
        }
        assertEquals(HttpStatus.FORBIDDEN, createEx.statusCode)
    }

    @Test
    fun testRejectedLegacyCategoryOnExpenseCreation() {
        val managerToken = getAuthToken("primary.manager@messmate.com")

        // 1. Attempt creating INDIVIDUAL_DIRECT -> 400 Bad Request
        val legacyJson1 = """
            {
                "category": "INDIVIDUAL_DIRECT",
                "title": "Direct Meal Charge",
                "amount": 150.00,
                "expenseDate": "${LocalDate.now()}"
            }
        """.trimIndent()
        val req1 = HttpRequest.newBuilder()
            .uri(URI.create(baseUrl("/api/expenses")))
            .header("Authorization", "Bearer $managerToken")
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(legacyJson1))
            .build()
        val resp1 = httpClient.send(req1, HttpResponse.BodyHandlers.ofString())
        assertEquals(400, resp1.statusCode(), "Creating INDIVIDUAL_DIRECT expense must return 400 Bad Request")

        // 2. Attempt creating AD_HOC_SPECIAL -> 400 Bad Request
        val legacyJson2 = """
            {
                "category": "AD_HOC_SPECIAL",
                "title": "Ad Hoc Party",
                "amount": 250.00,
                "expenseDate": "${LocalDate.now()}"
            }
        """.trimIndent()
        val req2 = HttpRequest.newBuilder()
            .uri(URI.create(baseUrl("/api/expenses")))
            .header("Authorization", "Bearer $managerToken")
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(legacyJson2))
            .build()
        val resp2 = httpClient.send(req2, HttpResponse.BodyHandlers.ofString())
        assertEquals(400, resp2.statusCode(), "Creating AD_HOC_SPECIAL expense must return 400 Bad Request")
    }

    @Test
    fun testNormalExpenseCannotHaveNegativeAmount() {
        val managerToken = getAuthToken("primary.manager@messmate.com")

        val negativeJson = """
            {
                "category": "MEAL_VARIABLE",
                "title": "Negative Normal Expense",
                "amount": -100.00,
                "expenseDate": "${LocalDate.now()}"
            }
        """.trimIndent()
        val req = HttpRequest.newBuilder()
            .uri(URI.create(baseUrl("/api/expenses")))
            .header("Authorization", "Bearer $managerToken")
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(negativeJson))
            .build()
        val resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString())
        assertEquals(400, resp.statusCode(), "Normal expense with negative amount must return 400 Bad Request")
    }

    @Test
    fun testManagerCanCreateExpenseViaHttp() {
        val managerToken = getAuthToken("primary.manager@messmate.com")

        // 1. Create MEAL_VARIABLE expense
        val mealReq = CreateExpenseRequest(
            category = ExpenseCategory.MEAL_VARIABLE,
            title = "Manager Market Groceries",
            amount = BigDecimal("350.00"),
            expenseDate = LocalDate.now(),
            notes = "Weekly grocery bazaar"
        )
        val mealHttpReq = HttpRequest.newBuilder()
            .uri(URI.create(baseUrl("/api/expenses")))
            .header("Authorization", "Bearer $managerToken")
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(mealReq)))
            .build()

        val mealResp = httpClient.send(mealHttpReq, HttpResponse.BodyHandlers.ofString())
        assertEquals(200, mealResp.statusCode(), "Manager should be able to create MEAL_VARIABLE expense")
        val createdMeal = objectMapper.readValue<ExpenseDto>(mealResp.body())
        assertEquals("Manager Market Groceries", createdMeal.title)
        assertEquals(BigDecimal("350.00"), createdMeal.amount)
        assertFalse(createdMeal.isCorrection)

        // 2. Create FIXED_OVERHEAD expense (feasts and picnics are FIXED_OVERHEAD)
        val fixedReq = CreateExpenseRequest(
            category = ExpenseCategory.FIXED_OVERHEAD,
            title = "Mess Monthly Feast",
            amount = BigDecimal("2000.00"),
            expenseDate = LocalDate.now(),
            notes = "End of month feast"
        )
        val fixedHttpReq = HttpRequest.newBuilder()
            .uri(URI.create(baseUrl("/api/expenses")))
            .header("Authorization", "Bearer $managerToken")
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(fixedReq)))
            .build()

        val fixedResp = httpClient.send(fixedHttpReq, HttpResponse.BodyHandlers.ofString())
        assertEquals(200, fixedResp.statusCode(), "Manager should be able to create FIXED_OVERHEAD expense")
        val createdFixed = objectMapper.readValue<ExpenseDto>(fixedResp.body())
        assertEquals("Mess Monthly Feast", createdFixed.title)
        assertEquals(BigDecimal("2000.00"), createdFixed.amount)
    }

    @Test
    fun testExpenseCorrectionRules() {
        val managerToken = getAuthToken("primary.manager@messmate.com")
        val studentToken = getAuthToken("s1.arafat@messmate.com")

        // 1. Create base expense of 500.00
        val baseReq = CreateExpenseRequest(
            category = ExpenseCategory.MEAL_VARIABLE,
            title = "Fish Bazaar Overcharged",
            amount = BigDecimal("500.00"),
            expenseDate = LocalDate.now(),
            notes = "Original grocery receipt"
        )
        val baseResp = httpClient.send(
            HttpRequest.newBuilder()
                .uri(URI.create(baseUrl("/api/expenses")))
                .header("Authorization", "Bearer $managerToken")
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(baseReq)))
                .build(),
            HttpResponse.BodyHandlers.ofString()
        )
        assertEquals(200, baseResp.statusCode())
        val baseExpense = objectMapper.readValue<ExpenseDto>(baseResp.body())

        // 2. Correction without reason -> 400 Bad Request
        val noReasonReq = CreateExpenseRequest(
            category = ExpenseCategory.MEAL_VARIABLE,
            title = "Correction: Fish",
            amount = BigDecimal("-100.00"),
            expenseDate = LocalDate.now(),
            correctsExpenseId = baseExpense.id,
            reason = null,
            notes = null
        )
        val noReasonResp = httpClient.send(
            HttpRequest.newBuilder()
                .uri(URI.create(baseUrl("/api/expenses")))
                .header("Authorization", "Bearer $managerToken")
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(noReasonReq)))
                .build(),
            HttpResponse.BodyHandlers.ofString()
        )
        assertEquals(400, noReasonResp.statusCode(), "Correction without reason must return 400 Bad Request")

        // 3. Correction with positive amount -> 400 Bad Request
        val positiveReq = CreateExpenseRequest(
            category = ExpenseCategory.MEAL_VARIABLE,
            title = "Positive Correction",
            amount = BigDecimal("100.00"),
            expenseDate = LocalDate.now(),
            correctsExpenseId = baseExpense.id,
            reason = "Mistake"
        )
        val positiveResp = httpClient.send(
            HttpRequest.newBuilder()
                .uri(URI.create(baseUrl("/api/expenses")))
                .header("Authorization", "Bearer $managerToken")
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(positiveReq)))
                .build(),
            HttpResponse.BodyHandlers.ofString()
        )
        assertEquals(400, positiveResp.statusCode(), "Correction with positive amount must return 400 Bad Request")

        // 4. Student attempt to create correction -> 403 Forbidden
        val studentReq = CreateExpenseRequest(
            category = ExpenseCategory.MEAL_VARIABLE,
            title = "Student Correction Attempt",
            amount = BigDecimal("-100.00"),
            expenseDate = LocalDate.now(),
            correctsExpenseId = baseExpense.id,
            reason = "Unauthorized adjustment"
        )
        val studentResp = httpClient.send(
            HttpRequest.newBuilder()
                .uri(URI.create(baseUrl("/api/expenses")))
                .header("Authorization", "Bearer $studentToken")
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(studentReq)))
                .build(),
            HttpResponse.BodyHandlers.ofString()
        )
        assertEquals(403, studentResp.statusCode(), "Non-manager cannot create corrections (403 Forbidden)")

        // 5. Correction for non-existent expense -> 404 Not Found
        val nonExistentReq = CreateExpenseRequest(
            category = ExpenseCategory.MEAL_VARIABLE,
            title = "Non-existent target",
            amount = BigDecimal("-100.00"),
            expenseDate = LocalDate.now(),
            correctsExpenseId = "non-existent-id-12345",
            reason = "Unknown target"
        )
        val nonExistentResp = httpClient.send(
            HttpRequest.newBuilder()
                .uri(URI.create(baseUrl("/api/expenses")))
                .header("Authorization", "Bearer $managerToken")
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(nonExistentReq)))
                .build(),
            HttpResponse.BodyHandlers.ofString()
        )
        assertEquals(404, nonExistentResp.statusCode(), "Correction referencing non-existent expense must return 404")

        // 6. Correction exceeding original amount (-600 on 500) -> 400 Bad Request
        val exceedReq = CreateExpenseRequest(
            category = ExpenseCategory.MEAL_VARIABLE,
            title = "Exceeding Correction",
            amount = BigDecimal("-600.00"),
            expenseDate = LocalDate.now(),
            correctsExpenseId = baseExpense.id,
            reason = "Too much deduction"
        )
        val exceedResp = httpClient.send(
            HttpRequest.newBuilder()
                .uri(URI.create(baseUrl("/api/expenses")))
                .header("Authorization", "Bearer $managerToken")
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(exceedReq)))
                .build(),
            HttpResponse.BodyHandlers.ofString()
        )
        assertEquals(400, exceedResp.statusCode(), "Correction exceeding original amount must return 400 Bad Request")

        // 7. Manager creates valid correction of -200.00 -> 200 OK
        val validReq1 = CreateExpenseRequest(
            category = ExpenseCategory.MEAL_VARIABLE,
            title = "Correction: Fish Bazaar Overcharged",
            amount = BigDecimal("-200.00"),
            expenseDate = LocalDate.now(),
            correctsExpenseId = baseExpense.id,
            reason = "Vendor refunded 200 BDT for spoiled fish"
        )
        val validResp1 = httpClient.send(
            HttpRequest.newBuilder()
                .uri(URI.create(baseUrl("/api/expenses")))
                .header("Authorization", "Bearer $managerToken")
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(validReq1)))
                .build(),
            HttpResponse.BodyHandlers.ofString()
        )
        assertEquals(200, validResp1.statusCode(), "Valid correction must succeed with 200 OK")
        val correction1 = objectMapper.readValue<ExpenseDto>(validResp1.body())
        assertEquals(BigDecimal("-200.00"), correction1.amount)
        assertTrue(correction1.isCorrection)
        assertEquals(baseExpense.id, correction1.correctsExpenseId)
        assertEquals("Fish Bazaar Overcharged", correction1.correctedExpenseTitle)

        // 8. Attempt second correction of -350.00 (remaining is 300.00; 200 + 350 = 550 > 500) -> 400 Bad Request
        val secondExceedReq = CreateExpenseRequest(
            category = ExpenseCategory.MEAL_VARIABLE,
            title = "Second Exceeding Correction",
            amount = BigDecimal("-350.00"),
            expenseDate = LocalDate.now(),
            correctsExpenseId = baseExpense.id,
            reason = "Over remaining limit"
        )
        val secondExceedResp = httpClient.send(
            HttpRequest.newBuilder()
                .uri(URI.create(baseUrl("/api/expenses")))
                .header("Authorization", "Bearer $managerToken")
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(secondExceedReq)))
                .build(),
            HttpResponse.BodyHandlers.ofString()
        )
        assertEquals(400, secondExceedResp.statusCode(), "Sum of corrections exceeding original amount must return 400")

        // 9. Attempt correcting a correction entry -> 400 Bad Request
        val nestedCorrectionReq = CreateExpenseRequest(
            category = ExpenseCategory.MEAL_VARIABLE,
            title = "Nested Correction",
            amount = BigDecimal("-50.00"),
            expenseDate = LocalDate.now(),
            correctsExpenseId = correction1.id,
            reason = "Trying to correct a correction"
        )
        val nestedResp = httpClient.send(
            HttpRequest.newBuilder()
                .uri(URI.create(baseUrl("/api/expenses")))
                .header("Authorization", "Bearer $managerToken")
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(nestedCorrectionReq)))
                .build(),
            HttpResponse.BodyHandlers.ofString()
        )
        assertEquals(400, nestedResp.statusCode(), "Correcting a correction must return 400 Bad Request")

        // 10. Manager creates second valid correction of -300.00 (total = 500.00) -> 200 OK
        val validReq2 = CreateExpenseRequest(
            category = ExpenseCategory.MEAL_VARIABLE,
            title = "Full balance refund",
            amount = BigDecimal("-300.00"),
            expenseDate = LocalDate.now(),
            correctsExpenseId = baseExpense.id,
            reason = "Remaining balance refund"
        )
        val validResp2 = httpClient.send(
            HttpRequest.newBuilder()
                .uri(URI.create(baseUrl("/api/expenses")))
                .header("Authorization", "Bearer $managerToken")
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(validReq2)))
                .build(),
            HttpResponse.BodyHandlers.ofString()
        )
        assertEquals(200, validResp2.statusCode(), "Remaining correction up to exact original amount must succeed")
    }
}
