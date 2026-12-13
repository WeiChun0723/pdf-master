package com.weiclai.pdfmaster.pdf

import io.swagger.v3.oas.annotations.Operation
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.multipart.MultipartFile

@RestController
@RequestMapping("/api/pdf")
class PdfController(
    private val pdfService: PdfService,
) {
    @PostMapping("/combine", consumes = [MediaType.MULTIPART_FORM_DATA_VALUE])
    @Operation(summary = "Combine multiple PDF files")
    fun combinePdf(
        @RequestParam("files") files: List<MultipartFile>,
    ): ResponseEntity<ByteArray> = attachment("combined.pdf", pdfService.combine(files), MediaType.APPLICATION_PDF)

    @PostMapping("/add-watermark", consumes = [MediaType.MULTIPART_FORM_DATA_VALUE])
    @Operation(summary = "Add watermark to PDF")
    fun addWatermark(
        @RequestParam("file") file: MultipartFile,
        @RequestParam("watermarkText", defaultValue = "Testing") watermarkText: String,
        @RequestParam("fontSize", defaultValue = "45") fontSize: Float,
        @RequestParam("rotation", defaultValue = "45") rotation: Float,
    ): ResponseEntity<ByteArray> =
        attachment(
            "watermarked.pdf",
            pdfService.watermark(file, watermarkText, fontSize, rotation),
            MediaType.APPLICATION_PDF,
        )

    @PostMapping("/convert", consumes = [MediaType.MULTIPART_FORM_DATA_VALUE])
    @Operation(summary = "Convert PDF to DOCX (text only) or PNG archive")
    fun convertPdf(
        @RequestParam("file") file: MultipartFile,
        @RequestParam("fileType", defaultValue = "DOCX") fileType: FileType,
    ): ResponseEntity<ByteArray> = attachment(fileType.filename, pdfService.convert(file, fileType), fileType.mediaType)

    private fun attachment(
        filename: String,
        bytes: ByteArray,
        mediaType: MediaType,
    ): ResponseEntity<ByteArray> =
        ResponseEntity
            .ok()
            .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=$filename")
            .contentLength(bytes.size.toLong())
            .contentType(mediaType)
            .body(bytes)
}
