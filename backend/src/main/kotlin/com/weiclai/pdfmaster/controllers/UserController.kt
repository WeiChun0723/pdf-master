package com.weiclai.pdfmaster.controllers

import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.Parameter
import org.springframework.http.CacheControl
import org.springframework.http.ResponseEntity
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

data class UserInfo(
    val uid: String,
    val email: String?,
    val emailVerified: Boolean?,
    val name: String?,
    val picture: String?,
    val signInProvider: String?,
)

@RestController
@RequestMapping("/api/user")
class UserController {
    @GetMapping("/me")
    @Operation(summary = "Get authenticated user information")
    fun me(
        @Parameter(hidden = true)
        @AuthenticationPrincipal
        jwt: Jwt,
    ): ResponseEntity<UserInfo> {
        val firebase = jwt.getClaim<Map<String, Any>>("firebase")
        val userInfo =
            UserInfo(
                uid = jwt.subject,
                email = jwt.getClaimAsString("email"),
                emailVerified = jwt.getClaimAsBoolean("email_verified"),
                name = jwt.getClaimAsString("name"),
                picture = jwt.getClaimAsString("picture"),
                signInProvider = firebase?.get("sign_in_provider") as? String,
            )
        return ResponseEntity
            .ok()
            .cacheControl(CacheControl.noStore())
            .body(userInfo)
    }
}
