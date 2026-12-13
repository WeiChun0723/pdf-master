package com.weiclai.pdfmaster

import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.runApplication
import org.springframework.context.annotation.Bean
import org.springframework.http.client.JdkClientHttpRequestFactory
import org.springframework.web.client.RestClient
import org.springframework.web.servlet.config.annotation.ViewControllerRegistry
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer
import java.net.http.HttpClient
import java.time.Duration

private val DOCS_REDIRECT_PATHS =
    listOf("/", "/docs", "/docs/", "/swagger-ui", "/swagger-ui/", "/swagger-ui/index.html")

@SpringBootApplication
class PdfMasterApplication : WebMvcConfigurer {
    override fun addViewControllers(registry: ViewControllerRegistry) {
        for (path in DOCS_REDIRECT_PATHS) {
            registry.addRedirectViewController(path, "/docs/index.html")
        }
    }

    @Bean
    fun restClient(): RestClient =
        RestClient
            .builder()
            .requestFactory(
                JdkClientHttpRequestFactory(
                    HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build(),
                ).apply { setReadTimeout(Duration.ofSeconds(10)) },
            ).build()
}

fun main(args: Array<String>) {
    runApplication<PdfMasterApplication>(*args)
}
