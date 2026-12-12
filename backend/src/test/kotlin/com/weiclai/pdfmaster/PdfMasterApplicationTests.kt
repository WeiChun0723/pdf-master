package com.weiclai.pdfmaster

import com.weiclai.pdfmaster.controllers.UserController
import com.weiclai.pdfmaster.pdf.FileType
import com.weiclai.pdfmaster.pdf.PdfService
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.apache.pdfbox.pdmodel.PDPageContentStream
import org.apache.pdfbox.pdmodel.common.PDRectangle
import org.apache.pdfbox.pdmodel.font.PDType1Font
import org.apache.pdfbox.pdmodel.font.Standard14Fonts
import org.apache.poi.xwpf.usermodel.XWPFDocument
import org.hamcrest.Matchers.allOf
import org.hamcrest.Matchers.containsString
import org.hamcrest.Matchers.startsWith
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.mock.web.MockMultipartFile
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.options
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.content
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.cookie
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.header
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.time.Instant

@SpringBootTest(
    properties = [
        "FIREBASE_PROJECT_ID=demo-project",
        "FIREBASE_WEB_API_KEY=test-api-key",
        "GOOGLE_CLIENT_ID=test-google-client-id",
        "GOOGLE_CLIENT_SECRET=test-google-client-secret",
    ],
)
@AutoConfigureMockMvc
class PdfMasterApplicationTests {
    @Autowired
    private lateinit var mockMvc: MockMvc

    @Autowired
    private lateinit var pdfService: PdfService

    @Autowired
    private lateinit var userController: UserController

    @Test
    fun pdfApiRequiresCsrfAndAuthentication() {
        mockMvc
            .perform(post("/api/pdf/combine").contentType(MediaType.MULTIPART_FORM_DATA))
            .andExpect(status().isForbidden)

        val csrfCookie =
            mockMvc
                .perform(get("/auth/session"))
                .andReturn()
                .response
                .getCookie("XSRF-TOKEN")!!
        mockMvc
            .perform(
                post("/api/pdf/combine")
                    .cookie(csrfCookie)
                    .header("X-XSRF-TOKEN", csrfCookie.value)
                    .contentType(MediaType.MULTIPART_FORM_DATA),
            ).andExpect(status().isUnauthorized)
    }

    @Test
    fun loginUsesPkceAndSecureHttpOnlyFlowCookie() {
        mockMvc
            .perform(get("/auth/login"))
            .andExpect(status().isFound)
            .andExpect(
                header().string(
                    HttpHeaders.LOCATION,
                    allOf(
                        startsWith("https://accounts.google.com/o/oauth2/v2/auth?"),
                        containsString("client_id=test-google-client-id"),
                        containsString("response_type=code"),
                        containsString("code_challenge="),
                        containsString("code_challenge_method=S256"),
                        containsString("redirect_uri=http://localhost:8080/auth/callback"),
                        containsString("state="),
                    ),
                ),
            ).andExpect(cookie().exists("__Host-pdf-master-oauth"))
            .andExpect(cookie().httpOnly("__Host-pdf-master-oauth", true))
            .andExpect(cookie().path("__Host-pdf-master-oauth", "/"))
            .andExpect(cookie().secure("__Host-pdf-master-oauth", true))
            .andExpect(header().string("Clear-Site-Data", "\"storage\""))
    }

    @Test
    fun callbackRejectsInvalidStateAndClearsFlowCookie() {
        mockMvc
            .perform(get("/auth/callback").param("code", "fake-code").param("state", "wrong-state"))
            .andExpect(status().isFound)
            .andExpect(header().string(HttpHeaders.LOCATION, "/login.html?error=invalid_login"))
            .andExpect(cookie().maxAge("__Host-pdf-master-oauth", 0))
            .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
    }

    @Test
    fun logoutClearsSessionCookies() {
        val csrfCookie =
            mockMvc
                .perform(get("/auth/session"))
                .andReturn()
                .response
                .getCookie("XSRF-TOKEN")!!

        mockMvc
            .perform(
                post("/auth/logout")
                    .cookie(csrfCookie)
                    .header("X-XSRF-TOKEN", csrfCookie.value),
            ).andExpect(status().isNoContent)
            .andExpect(cookie().maxAge("__Host-pdf-master-access", 0))
            .andExpect(cookie().maxAge("__Host-pdf-master-refresh", 0))
            .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
    }

    @Test
    fun missingSessionCreatesCsrfCookieWithoutExposingTokens() {
        mockMvc
            .perform(get("/auth/session"))
            .andExpect(status().isUnauthorized)
            .andExpect(cookie().exists("XSRF-TOKEN"))
            .andExpect(cookie().httpOnly("XSRF-TOKEN", false))
            .andExpect(cookie().secure("XSRF-TOKEN", true))
            .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
            .andExpect(
                header().string(
                    "Content-Security-Policy",
                    "default-src 'self'; base-uri 'none'; connect-src 'self'; font-src 'self'; form-action 'self'; frame-ancestors 'none'; img-src 'self' data:; object-src 'none'; script-src 'self'; style-src 'self' 'unsafe-inline'",
                ),
            ).andExpect(header().string("Referrer-Policy", "no-referrer"))
            .andExpect(header().string("X-Content-Type-Options", "nosniff"))
            .andExpect(header().string("X-Frame-Options", "DENY"))
    }

    @Test
    fun crossOriginApiRequestsAreNotAllowed() {
        mockMvc
            .perform(
                options("/api/pdf/combine")
                    .header(HttpHeaders.ORIGIN, "https://attacker.example")
                    .header(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD, "POST"),
            ).andExpect(header().doesNotExist(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN))
    }

    @Test
    fun userInfoRequiresAuthentication() {
        mockMvc
            .perform(get("/api/user/me"))
            .andExpect(status().isUnauthorized)
    }

    @Test
    fun userInfoReturnsFirebaseJwtClaims() {
        val now = Instant.now()
        val jwt =
            Jwt
                .withTokenValue("test-token")
                .header("alg", "RS256")
                .subject("firebase-uid-123")
                .issuedAt(now)
                .expiresAt(now.plusSeconds(3600))
                .claim("email", "user@example.com")
                .claim("email_verified", true)
                .claim("name", "Test User")
                .claim("picture", "https://example.com/avatar.png")
                .claim("firebase", mapOf("sign_in_provider" to "google.com"))
                .build()

        val response = userController.me(jwt)

        assertEquals("no-store", response.headers.cacheControl)
        assertEquals("firebase-uid-123", response.body?.uid)
        assertEquals("user@example.com", response.body?.email)
        assertEquals(true, response.body?.emailVerified)
        assertEquals("Test User", response.body?.name)
        assertEquals("https://example.com/avatar.png", response.body?.picture)
        assertEquals("google.com", response.body?.signInProvider)
    }

    @Test
    fun openApiExposesUserInfoWithoutJwtParameter() {
        mockMvc
            .perform(get("/openapi"))
            .andExpect(status().isOk)
            .andExpect(content().string(containsString("\"/api/user/me\"")))
    }

    @Test
    fun swaggerUiAndRootRedirectToAuthenticatedDocs() {
        for (path in listOf("/", "/docs", "/docs/", "/swagger-ui", "/swagger-ui/", "/swagger-ui/index.html")) {
            mockMvc
                .perform(get(path))
                .andExpect(status().isFound)
                .andExpect(header().string(HttpHeaders.LOCATION, "/docs/index.html"))
        }

        mockMvc
            .perform(get("/swagger-ui.html"))
            .andExpect(status().isFound)

        mockMvc
            .perform(get("/swagger-ui/swagger-ui.css"))
            .andExpect(status().isOk)
        mockMvc
            .perform(get("/swagger-ui/swagger-ui-bundle.js"))
            .andExpect(status().isOk)
    }

    @Test
    fun docxConversionReturnsADocxAttachment() {
        val pdfBytes =
            PDDocument().use { document ->
                val page = PDPage(PDRectangle(200f, 200f))
                document.addPage(page)
                PDPageContentStream(document, page).use { content ->
                    content.beginText()
                    content.setFont(PDType1Font(Standard14Fonts.FontName.HELVETICA), 12f)
                    content.newLineAtOffset(20f, 100f)
                    content.showText("PDF Master")
                    content.endText()
                }
                ByteArrayOutputStream().also { document.save(it) }.toByteArray()
            }

        val docx =
            pdfService.convert(
                MockMultipartFile("file", "source.pdf", MediaType.APPLICATION_PDF_VALUE, pdfBytes),
                FileType.DOCX,
            )

        XWPFDocument(ByteArrayInputStream(docx)).use { document ->
            assertEquals(
                "PDF Master",
                document.paragraphs
                    .single()
                    .text
                    .trim(),
            )
        }
    }
}
