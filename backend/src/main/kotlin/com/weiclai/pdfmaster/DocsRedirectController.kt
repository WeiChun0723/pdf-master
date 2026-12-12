package com.weiclai.pdfmaster

import org.springframework.stereotype.Controller
import org.springframework.web.bind.annotation.GetMapping

@Controller
class DocsRedirectController {
    @GetMapping(
        "/",
        "/docs",
        "/docs/",
        "/swagger-ui",
        "/swagger-ui/",
        "/swagger-ui/index.html",
    )
    fun redirectToDocs(): String = "redirect:/docs/index.html"
}
