package com.weiclai.pdfmaster.pdf

import org.apache.pdfbox.Loader
import org.apache.pdfbox.multipdf.PDFMergerUtility
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPageContentStream
import org.apache.pdfbox.pdmodel.PDPageContentStream.AppendMode
import org.apache.pdfbox.pdmodel.font.PDType1Font
import org.apache.pdfbox.pdmodel.font.Standard14Fonts
import org.apache.pdfbox.pdmodel.graphics.state.PDExtendedGraphicsState
import org.apache.pdfbox.rendering.ImageType
import org.apache.pdfbox.rendering.PDFRenderer
import org.apache.pdfbox.text.PDFTextStripper
import org.apache.pdfbox.util.Matrix
import org.springframework.beans.factory.annotation.Value
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.stereotype.Service
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.multipart.MultipartFile
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.Arrays
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.imageio.ImageIO
import kotlin.math.cos
import kotlin.math.sin

private val PDF_MAGIC = "%PDF".toByteArray(Charsets.US_ASCII)
private const val MAX_WATERMARK_FONT_SIZE = 500f
private val LINE_SPLIT = Regex("\\r?\\n")

private const val DOCX_CONTENT_TYPES =
    """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>""" +
        """<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">""" +
        """<Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>""" +
        """<Default Extension="xml" ContentType="application/xml"/>""" +
        """<Override PartName="/word/document.xml" """ +
        """ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/>""" +
        """</Types>"""

private const val DOCX_RELS =
    """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>""" +
        """<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">""" +
        """<Relationship Id="rId1" """ +
        """Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" """ +
        """Target="word/document.xml"/>""" +
        """</Relationships>"""

enum class FileType(
    val filename: String,
    val mediaType: MediaType,
) {
    DOCX(
        "word.docx",
        MediaType.parseMediaType("application/vnd.openxmlformats-officedocument.wordprocessingml.document"),
    ),
    PNG("images.zip", MediaType.parseMediaType("application/zip")),
}

@ResponseStatus(HttpStatus.BAD_REQUEST)
class PdfRequestException(
    message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause)

@Service
class PdfService(
    @param:Value("\${pdf.max-pages:100}") private val maxPages: Int,
    @param:Value("\${pdf.render-dpi:300}") private val renderDpi: Float,
) {
    fun combine(files: List<MultipartFile>): ByteArray {
        if (files.isEmpty()) throw PdfRequestException("No files")
        val documents = mutableListOf<PDDocument>()
        try {
            var totalPages = 0
            for (file in files) {
                val doc = loadValidated(file)
                documents += doc
                totalPages += doc.numberOfPages
                if (totalPages > maxPages) throw PdfRequestException("Combined PDF exceeds $maxPages pages")
            }
            PDDocument().use { destination ->
                val merger = PDFMergerUtility()
                documents.forEach { merger.appendDocument(destination, it) }
                return destination.toByteArray()
            }
        } catch (ex: IOException) {
            throw PdfRequestException("Invalid PDF", ex)
        } finally {
            documents.forEach { runCatching(it::close) }
        }
    }

    fun watermark(
        file: MultipartFile,
        text: String,
        fontSize: Float,
        rotation: Float,
    ): ByteArray {
        if (text.isBlank()) throw PdfRequestException("Watermark text must not be blank")
        if (!fontSize.isFinite() || fontSize <= 0f || fontSize > MAX_WATERMARK_FONT_SIZE) {
            throw PdfRequestException("Invalid font size")
        }
        if (!rotation.isFinite()) throw PdfRequestException("Invalid rotation")

        // ponytail: Helvetica, embed a TTF if watermark text needs non-Latin glyphs
        val font = PDType1Font(Standard14Fonts.FontName.HELVETICA)
        val textWidth =
            try {
                font.getStringWidth(text) / 1000f * fontSize
            } catch (ex: IllegalArgumentException) {
                throw PdfRequestException("Unsupported watermark text", ex)
            }
        val radians = Math.toRadians(rotation.toDouble())
        val cos = cos(radians).toFloat()
        val sin = sin(radians).toFloat()
        val offsetX = -textWidth / 2f
        val graphicsState = PDExtendedGraphicsState().apply { nonStrokingAlphaConstant = 0.2f }

        return withPdf(file) { document ->
            for (page in document.pages) {
                PDPageContentStream(document, page, AppendMode.APPEND, true, true).use { content ->
                    content.setGraphicsStateParameters(graphicsState)
                    content.setNonStrokingColor(0.75f)
                    content.setFont(font, fontSize)

                    val box = page.mediaBox
                    val centerX = box.lowerLeftX + box.width / 2
                    val centerY = box.lowerLeftY + box.height / 2
                    val matrix =
                        Matrix(
                            cos,
                            sin,
                            -sin,
                            cos,
                            centerX + offsetX * cos,
                            centerY + offsetX * sin,
                        )
                    content.beginText()
                    content.setTextMatrix(matrix)
                    content.showText(text)
                    content.endText()
                }
            }
            document.toByteArray()
        }
    }

    fun convert(
        file: MultipartFile,
        fileType: FileType,
    ): ByteArray =
        when (fileType) {
            FileType.DOCX -> convertToWordDocument(file)
            FileType.PNG -> convertToPngZip(file)
        }

    private fun convertToPngZip(file: MultipartFile): ByteArray =
        withPdf(file) { document ->
            val renderer = PDFRenderer(document)
            val zipBytes = ByteArrayOutputStream()
            ZipOutputStream(zipBytes).use { zipOut ->
                for (page in 0 until document.numberOfPages) {
                    val image = renderer.renderImageWithDPI(page, renderDpi, ImageType.RGB)
                    zipOut.putNextEntry(ZipEntry("image-$page.png"))
                    ImageIO.write(image, "png", zipOut)
                    zipOut.closeEntry()
                }
            }
            zipBytes.toByteArray()
        }

    private fun convertToWordDocument(file: MultipartFile): ByteArray =
        withPdf(file) { document ->
            val paragraphs = PDFTextStripper().getText(document).trimEnd('\r', '\n').split(LINE_SPLIT)
            // ponytail: minimal OOXML ZIP writer for plain text; add a library only if rich formatting is required
            val documentXml =
                buildString {
                    append("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?>""")
                    append("""<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:body>""")
                    for (line in paragraphs) {
                        append("""<w:p><w:r><w:t xml:space="preserve">""")
                        appendXmlEscaped(line)
                        append("""</w:t></w:r></w:p>""")
                    }
                    append("""</w:body></w:document>""")
                }
            val out = ByteArrayOutputStream()
            ZipOutputStream(out).use { zip ->
                zip.writeTextEntry("[Content_Types].xml", DOCX_CONTENT_TYPES)
                zip.writeTextEntry("_rels/.rels", DOCX_RELS)
                zip.writeTextEntry("word/document.xml", documentXml)
            }
            out.toByteArray()
        }

    private fun ZipOutputStream.writeTextEntry(
        name: String,
        content: String,
    ) {
        putNextEntry(ZipEntry(name))
        write(content.toByteArray(Charsets.UTF_8))
        closeEntry()
    }

    private fun StringBuilder.appendXmlEscaped(text: String) {
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            i += Character.charCount(cp)
            when {
                cp == '&'.code -> append("&amp;")
                cp == '<'.code -> append("&lt;")
                cp == '>'.code -> append("&gt;")
                cp == 0x9 || cp in 0x20..0xD7FF || cp in 0xE000..0xFFFD || cp in 0x10000..0x10FFFF ->
                    appendCodePoint(cp)
            }
        }
    }

    private fun <T> withPdf(
        file: MultipartFile,
        block: (PDDocument) -> T,
    ): T =
        try {
            loadValidated(file).use(block)
        } catch (ex: IOException) {
            throw PdfRequestException("Invalid PDF", ex)
        }

    private fun loadValidated(file: MultipartFile): PDDocument {
        if (file.isEmpty) throw PdfRequestException("Empty file")
        val bytes = file.bytes
        if (bytes.size < PDF_MAGIC.size || !Arrays.equals(bytes, 0, PDF_MAGIC.size, PDF_MAGIC, 0, PDF_MAGIC.size)) {
            throw PdfRequestException("Not a PDF")
        }
        val document = Loader.loadPDF(bytes)
        if (document.numberOfPages > maxPages) {
            runCatching(document::close)
            throw PdfRequestException("PDF exceeds $maxPages pages")
        }
        return document
    }

    private fun PDDocument.toByteArray(): ByteArray = ByteArrayOutputStream().also(::save).toByteArray()
}
