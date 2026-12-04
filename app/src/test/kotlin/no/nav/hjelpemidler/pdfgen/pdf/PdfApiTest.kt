package no.nav.hjelpemidler.pdfgen.pdf

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.LoggerContext
import ch.qos.logback.classic.turbo.TurboFilter
import ch.qos.logback.core.spi.FilterReply
import io.kotest.assertions.withClue
import io.kotest.matchers.doubles.shouldBeGreaterThanOrEqual
import io.kotest.matchers.doubles.shouldBeLessThanOrEqual
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.ints.shouldBeLessThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.ktor.client.call.body
import io.ktor.client.request.forms.FormBuilder
import io.ktor.client.request.forms.formData
import io.ktor.client.request.forms.submitFormWithBinaryData
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.withCharset
import io.ktor.server.testing.testApplication
import no.nav.hjelpemidler.pdfgen.main
import no.nav.hjelpemidler.pdfgen.template.SoknadTemplateService
import no.nav.hjelpemidler.serialization.jackson.jsonMapper
import org.apache.pdfbox.Loader
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.rendering.PDFRenderer
import org.apache.pdfbox.text.PDFTextStripper
import org.apache.pdfbox.text.TextPosition
import org.jsoup.Jsoup
import org.slf4j.LoggerFactory
import org.slf4j.Marker
import tools.jackson.module.kotlin.readValue
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.ConcurrentLinkedQueue
import javax.imageio.ImageIO
import kotlin.math.abs
import kotlin.test.Test

class PdfApiTest {
    private val pdfService = PdfService()

    private val html = javaClass
        .inputStream("/html/notat.html")
        .use { it.buffered().readAllBytes().toString(Charsets.UTF_8) }

    @Test
    fun `Skal konvertere HTML til PDF`() = testApplication {
        application { main() }

        val response = client.post("/api/html-til-pdf") {
            setBody(html)
        }

        response.status shouldBe HttpStatusCode.OK
        response.contentType() shouldBe ContentType.Application.Pdf
    }

    @Test
    fun `Skal kombinere til PDF uten feil`() = testApplication {
        application { main() }

        val pdf = lagPdf(html)
        val response = client.submitFormWithBinaryData("/api/kombiner-til-pdf", formData {
            appendPdf("pdf1", pdf)
            appendPdf("pdf2", pdf)
            appendPdf("pdf3", pdf)
        })

        response.status shouldBe HttpStatusCode.OK
        response.contentType() shouldBe ContentType.Application.Pdf

        val kombinertPdf = ByteArrayOutputStream().use {
            pdfService.kombinerPdf(
                listOf(pdf, pdf, pdf),
                it
            )
            it.toByteArray()
        }

        val body = response.body<ByteArray>()
        body.size shouldBe kombinertPdf.size
    }

    private val svartidsbrevJson = """
        {
          "navn": "Berømt Aktivitet",
          "fødselsnummer": "26848497710",
          "saksnummer": "1005",
          "dato": "2026-11-17T09:00:00Z",
          "mottattDato": "2026-10-01",
          "saksbehandler": "Kari Saksbehandler",
          "enhet": "Nav Hjelpemiddelsentral Oslo",
          "antallUker": "4 uker",
          "årsak": "Vi venter på opplysninger fra kommunen."
        }
    """.trimIndent()

    @Test
    fun `Skal lage svartidsbrev som PDF`() = testApplication {
        application { main() }

        for (målform in listOf("bokmål", "nynorsk")) {
            val response = client.post("/api/brev/hotsak/svartidsbrevJournalforing/$målform") {
                contentType(ContentType.Application.Json)
                setBody(svartidsbrevJson)
            }
            response.status shouldBe HttpStatusCode.OK
            response.contentType() shouldBe ContentType.Application.Pdf
        }
    }

    @Test
    fun `Skal lage enkelt svartidsbrev som PDF uten årsak`() = testApplication {
        application { main() }

        val utenÅrsak = svartidsbrevJson.replace(",\n  \"årsak\": \"Vi venter på opplysninger fra kommunen.\"", "")
        check("årsak" !in utenÅrsak)
        for (målform in listOf("bokmål", "nynorsk")) {
            val response = client.post("/api/brev/hotsak/svartidsbrevJournalforingEnkel/$målform") {
                contentType(ContentType.Application.Json)
                setBody(utenÅrsak)
            }
            response.status shouldBe HttpStatusCode.OK
            response.contentType() shouldBe ContentType.Application.Pdf
        }
    }

    @Test
    fun `Skal gi 400 ved manglende felt i svartidsbrev`() = testApplication {
        application { main() }

        val response = client.post("/api/brev/hotsak/svartidsbrevJournalforing/bokmål") {
            contentType(ContentType.Application.Json)
            setBody(svartidsbrevJson.replace("2026-11-17T09:00:00Z", "ikke-en-dato"))
        }
        response.status shouldBe HttpStatusCode.BadRequest

        val manglerFelt = client.post("/api/brev/hotsak/svartidsbrevJournalforing/bokmål") {
            contentType(ContentType.Application.Json)
            setBody("""{"navn": "Berømt Aktivitet"}""")
        }
        manglerFelt.status shouldBe HttpStatusCode.BadRequest
    }

    @Test
    fun `Skal gi 400 ved ukjent mappe`() = testApplication {
        application { main() }

        val response = client.post("/api/brev/ukjent/svartidsbrevJournalforing/bokmål") {
            contentType(ContentType.Application.Json)
            setBody(svartidsbrevJson)
        }
        response.status shouldBe HttpStatusCode.BadRequest
    }

    @Test
    fun `Skal lage behovsmelding brukerpassbytte og barnebrillekrav som lesbare PDF-er`() = testApplication {
        application { main() }
        for ((fixture, expectedPages, expectedText) in listOf(
            Triple(
                "behovsmelding",
                5,
                listOf(
                    "Søknad om hjelpemidler",
                    "Leveringsadresse Folkeregistrert adresse: Testveien 1, 0001 Teststed",
                    "Kategoriens hjelpemiddel",
                    "Kategoriens tilbehør",
                    "Testdør",
                    "testdor.pdf",
                    "kategori.pdf",
                    "stellebord.pdf",
                    "Vedlegg til veggmontert stellebord",
                    "test@example.invalid",
                    "Opplæringsansvarlig er gjort oppmerksom",
                    "Informasjon i testsaken",
                    "Advarsel i testsaken",
                    "Inline testvarsel",
                    "Hoftestøtter",
                ),
            ),
            Triple(
                "brukerpassbytte",
                1,
                listOf("Testbegrunnelse", "Testveien 2", "26848497710", "bekrefter"),
            ),
            Triple(
                "barnebrille",
                1,
                listOf(
                    "Tilskudd ved kjøp av briller til barn via optiker",
                    "Testbarn Testesen",
                    "26848497710",
                    "Testoptiker",
                    "123456789",
                    "Testveien 1, 0001 Teststed",
                    "1200.75",
                    "-2.5",
                    "0.75",
                    "1.25",
                    "-0.5",
                    "2026-11-24T10:15:30",
                    "2026-11-20",
                    "Testreferanse",
                    "hittil i år 2026",
                ),
            ),
        )) {
            val response = client.post("/api/$fixture") {
                contentType(ContentType.Application.Json)
                setBody(json(fixture))
            }
            response.status shouldBe HttpStatusCode.OK
            response.contentType() shouldBe ContentType.Application.Pdf
            val bytes = response.body<ByteArray>()
            File("build/test-results/pdfs").apply { mkdirs() }
                .resolve("soknad-$fixture.pdf").writeBytes(bytes)
            Loader.loadPDF(bytes).use { pdf ->
                pdf.numberOfPages shouldBe expectedPages
                pdf.documentCatalog.language shouldBe "nb"
                val text = tekstInnenforMarger(pdf, fixture)
                if (fixture != "barnebrille") text shouldContain "24.11.2026"
                for (expected in expectedText) {
                    text shouldContain expected
                }
                if (fixture == "behovsmelding") {
                    val positions = tekstplasseringer(pdf)
                    for ((number, name) in listOf(
                        "123456" to "Hoftestøtter",
                        "123457" to "Testtilbehør",
                        "223456" to "Kategoriens hjelpemiddel",
                        "223457" to "Kategoriens tilbehør",
                    )) {
                        kontrollerArtikkelavstand(positions, number, name)
                    }
                }
                for (page in 1..expectedPages) {
                    val pageText = PDFTextStripper().apply {
                        startPage = page
                        endPage = page
                    }.getText(pdf).replace(Regex("\\s+"), " ")
                    pageText shouldContain "side $page av $expectedPages"
                    if (fixture != "barnebrille") {
                        pageText shouldContain data(fixture).getValue("id").toString()
                    }
                }
            }
        }
    }

    @Test
    fun `Skal lage en innholdsrik søknad for PDF`() = testApplication {
        application { main() }
        val fixture = "behovsmelding-utvidet"
        val templateService = SoknadTemplateService()
        val document = Jsoup.parse(templateService.html("innsenderbehovsmelding", data(fixture)))
        val ordinary = Jsoup.parse(templateService.html("innsenderbehovsmelding", data("behovsmelding")))
        document.body().text().length shouldBeGreaterThan ordinary.body().text().length

        val response = client.post("/api/behovsmelding") {
            contentType(ContentType.Application.Json)
            setBody(json(fixture))
        }
        response.status shouldBe HttpStatusCode.OK
        response.contentType() shouldBe ContentType.Application.Pdf
        val bytes = response.body<ByteArray>()
        File("build/test-results/pdfs").apply { mkdirs() }
            .resolve("soknad-$fixture.pdf").writeBytes(bytes)

        Loader.loadPDF(bytes).use { pdf ->
            pdf.numberOfPages shouldBe 6
            pdf.documentCatalog.language shouldBe "nb"
            val id = data(fixture).getValue("id").toString()
            val texts = listOf(tekstInnenforMarger(pdf, fixture), PDFTextStripper().getText(pdf)).map {
                it.replace(Regex("side \\d+ av \\d+"), "")
                    .replace(id, "")
                    .replace(Regex("\\s+"), " ")
            }
            val text = texts.first()
            val elements = document.select("body p, body h1, body h2, body h3")
                .flatMap { it.getAllElements() }.distinct()
            for (element in elements) {
                val expected = element.ownText().replace(Regex("\\s+"), " ").trim()
                if (expected.isNotEmpty()) {
                    withClue("Missing HTML content in PDF: $expected") {
                        texts.any { expected in it } shouldBe true
                    }
                }
            }
            text shouldContain "Totalt: 9 stk. inkl. tilbehør"
            text shouldContain "Personens funksjon"
            val positions = tekstplasseringer(pdf)
            val title = finnTekst(positions, "Søknad om hjelpemidler")
            abs(title.posisjon.fontSize - 22.0) shouldBeLessThanOrEqual 0.05
            title.posisjon.font.name shouldContain "Semibold"
            val userName = finnTekst(positions, "Navn")
            abs(userName.posisjon.fontSize - 11.0) shouldBeLessThanOrEqual 0.05
            userName.posisjon.font.name shouldContain "Semibold"
            val userNumber = finnTekst(positions, "26848497710")
            abs(userNumber.posisjon.fontSize - 11.0) shouldBeLessThanOrEqual 0.05
            userNumber.posisjon.font.name shouldContain "Regular"
            text.indexOf("Telefon") shouldBeLessThan text.indexOf("Brukernummer")
            for ((label, value) in listOf(
                "Navn" to "Test Testesen",
                "Fødselsnummer" to "26848497710",
                "Brukernummer" to "1234567",
                "Leveringsadresse" to "Folkeregistrert adresse:",
                "Kontaktperson" to "Test Testesen (Hjelpemiddelbruker)",
                "Sittehøyde" to "48 cm etter utprøving.",
                "Tilgjengelig bredde" to "75 cm mellom dusjveggen og servanten.",
                "Tilpasning av håndtak" to "Håndtaket monteres på høyre krykke.",
            )) {
                withClue("$label must be immediately above its value") {
                    val labelPosition = finnTekst(positions, label)
                    val valuePosition = finnTekst(positions, value)
                    valuePosition.side shouldBe labelPosition.side
                    abs(valuePosition.posisjon.xDirAdj - labelPosition.posisjon.xDirAdj)
                        .toDouble() shouldBeLessThanOrEqual 0.5
                    val verticalDistance = (valuePosition.posisjon.yDirAdj - labelPosition.posisjon.yDirAdj).toDouble()
                    verticalDistance shouldBeGreaterThanOrEqual 12.0
                    verticalDistance shouldBeLessThanOrEqual 20.0
                }
            }
            val name = finnTekst(positions, "Kari Testformidler")
            abs(name.posisjon.fontSize - 10.0) shouldBeLessThanOrEqual 0.05
            val email = finnTekst(positions, "formidler@example.invalid")
            email.side shouldBe name.side
            abs(email.posisjon.yDirAdj - name.posisjon.yDirAdj).toDouble() shouldBeLessThanOrEqual 0.5
            val columnWidth = (pdf.getPage(name.side - 1).mediaBox.width - 128) / 2
            abs(email.posisjon.xDirAdj - name.posisjon.xDirAdj - columnWidth)
                .toDouble() shouldBeLessThanOrEqual 0.5
            val userLabel = finnTekst(positions, "Navn")
            val registryNote = finnTekst(positions, "Navn er hentet fra Folkeregisteret")
            registryNote.side shouldBe userLabel.side
            abs(registryNote.posisjon.yDirAdj - userLabel.posisjon.yDirAdj)
                .toDouble() shouldBeLessThanOrEqual 4.0
            (registryNote.posisjon.xDirAdj - userLabel.posisjon.xDirAdj)
                .toDouble() shouldBeGreaterThanOrEqual columnWidth.toDouble()
            text.indexOf("Utlevert fra fremskutt lager") shouldBeLessThan text.indexOf("Ispigg til testkrykke")
            text.indexOf("Ispigg til testkrykke") shouldBeLessThan text.indexOf("Testterskel, tredelt overgang")
            val product = finnTekst(positions, "Testkrakk med regulerbar sittehøyde")
            abs(product.posisjon.fontSize - 10.0) shouldBeLessThanOrEqual 0.05
            product.posisjon.font.name shouldContain "Semibold"
            kontrollerArtikkelavstand(positions, "100001", "Testkrakk med regulerbar sittehøyde")
            for ((number, name) in listOf(
                "200001" to "Ispigg til testkrykke",
                "200002" to "Polstret håndtak til testkrykke",
                "300001" to "Armlene til eksisterende arbeidsstol",
                "300002" to "Benstøtte til eksisterende arbeidsstol",
            )) {
                kontrollerArtikkelavstand(positions, number, name)
            }
            for (text in listOf("Tilpasning av håndtak", "Håndtaket monteres på høyre krykke.")) {
                abs(finnTekst(positions, text).posisjon.fontSize - product.posisjon.fontSize)
                    .toDouble() shouldBeLessThanOrEqual 0.01
            }
            val quantity = finnTekst(positions, "1 stk.")
            quantity.side shouldBe product.side
            abs(quantity.posisjon.yDirAdj - product.posisjon.yDirAdj).toDouble() shouldBeLessThanOrEqual 0.5
            (quantity.posisjon.xDirAdj - product.posisjon.xDirAdj).toDouble() shouldBeGreaterThanOrEqual 100.0
            for (page in 1..pdf.numberOfPages) {
                val pageText = PDFTextStripper().apply {
                    startPage = page
                    endPage = page
                }.getText(pdf).replace(Regex("\\s+"), " ")
                pageText shouldContain id
                pageText shouldContain "side $page av ${pdf.numberOfPages}"
            }
        }
    }

    @Test
    fun `Skal holde produktkategori og første opplysning på samme side`() {
        val document = Jsoup.parse(SoknadTemplateService().html("innsenderbehovsmelding", data("behovsmelding")))
        val category = document.select(".product-block")
            .single { it.selectFirst(".product-heading .typo-element")?.text() == "Veggmontert toalett" }
        val html = """
            <!DOCTYPE html>
            <html lang="nb"><head>${document.head().html()}</head>
            <body><div style="height: 650pt"></div>${category.outerHtml()}</body></html>
        """.trimIndent()
        val output = ByteArrayOutputStream()
        pdfService.lagPdf(html, output, fontSubstitution = false)
        Loader.loadPDF(output.toByteArray()).use { pdf ->
            pdf.numberOfPages shouldBe 2
            val positions = tekstplasseringer(pdf)
            val heading = finnTekst(positions, "Veggmontert toalett")
            val detail = finnTekst(positions, "Lengde veggmontert")
            heading.side shouldBe 2
            detail.side shouldBe heading.side
            (detail.posisjon.yDirAdj - heading.posisjon.yDirAdj).toDouble() shouldBeLessThanOrEqual 60.0
            tekstInnenforMarger(pdf, "produktkategori")
        }
    }

    @Test
    fun `Skal lage barnebrillekrav uten valgfrie brillestyrkefelt`() = testApplication {
        application { main() }
        for (prescription in listOf(emptyMap(), mapOf("høyreSfære" to -2.5), mapOf("venstreSylinder" to null))) {
            val response = client.post("/api/barnebrille") {
                contentType(ContentType.Application.Json)
                setBody(jsonMapper.writeValueAsString(data("barnebrille") + ("brilleseddel" to prescription)))
            }
            response.status shouldBe HttpStatusCode.OK
            Loader.loadPDF(response.body<ByteArray>()).use { pdf ->
                PDFTextStripper().getText(pdf).apply {
                    shouldContain("Testbarn Testesen")
                    shouldContain("1200.75")
                    shouldContain("2026-11-20")
                }
            }
        }
    }

    @Test
    fun `Skal gi 400 ved ugyldig JSON i behovsmelding`() = testApplication {
        application { main() }
        val response = client.post("/api/behovsmelding") {
            contentType(ContentType.Application.Json)
            setBody("{")
        }
        response.status shouldBe HttpStatusCode.BadRequest
    }

    @Test
    fun `Skal gi 500 uten delvis PDF ved feil under generering av brukerpassbytte`() = testApplication {
        application { main() }
        val expectedMessages = listOf(
            "Feil under generering av PDF brukerpassbytte: HandlebarsException",
            "Feil under generering av PDF: brukerpassbytte",
        )
        val capturedMessages = ConcurrentLinkedQueue<String>()
        val loggerContext = LoggerFactory.getILoggerFactory() as LoggerContext
        val filter = object : TurboFilter() {
            override fun decide(
                marker: Marker?,
                logger: Logger,
                level: Level,
                format: String?,
                params: Array<out Any?>?,
                throwable: Throwable?,
            ): FilterReply {
                if (logger.name == "no.nav.hjelpemidler.pdfgen.pdf.PdfApi" &&
                    level == Level.ERROR && format in expectedMessages
                ) {
                    capturedMessages.add(requireNotNull(format))
                    return FilterReply.DENY
                }
                return FilterReply.NEUTRAL
            }
        }
        filter.start()
        loggerContext.addTurboFilter(filter)
        try {
            val response = client.post("/api/brukerpassbytte") {
                contentType(ContentType.Application.Json)
                setBody(json("brukerpassbytte").replace("2026-11-24", "invalid-date"))
            }
            response.status shouldBe HttpStatusCode.InternalServerError
            response.contentType() shouldBe ContentType.Text.Plain.withCharset(Charsets.UTF_8)
            capturedMessages.toList() shouldBe expectedMessages
        } finally {
            loggerContext.turboFilterList.remove(filter)
            filter.stop()
        }
    }

    private fun tekstInnenforMarger(pdf: PDDocument, fixture: String): String =
        object : PDFTextStripper() {
            init {
                sortByPosition = true
            }

            override fun processTextPosition(text: TextPosition) {
                if (text.unicode.isNotBlank()) {
                    withClue("$fixture, page $currentPageNo, character '${text.unicode}'") {
                        text.xDirAdj.toDouble() shouldBeGreaterThanOrEqual 63.0
                        text.endX.toDouble() shouldBeLessThanOrEqual pdf.getPage(currentPageNo - 1).mediaBox.width - 63.0
                    }
                }
                super.processTextPosition(text)
            }
        }.getText(pdf).replace(Regex("\\s+"), " ")

    private data class PdfTegn(val verdi: Char, val side: Int, val posisjon: TextPosition)
    private data class PdfLinje(val tekst: String, val tegn: List<PdfTegn>)

    private fun tekstplasseringer(pdf: PDDocument): List<PdfLinje> {
        val positions = mutableListOf<PdfLinje>()
        object : PDFTextStripper() {
            init {
                sortByPosition = true
            }

            override fun writeString(text: String, textPositions: List<TextPosition>) {
                positions.add(PdfLinje(text, textPositions.flatMap { position ->
                    position.unicode.map { PdfTegn(it, currentPageNo, position) }
                }))
                super.writeString(text, textPositions)
            }
        }.getText(pdf)
        return positions
    }

    private fun finnTekst(positions: List<PdfLinje>, text: String): PdfTegn {
        val pattern = Regex("(?<![\\p{L}\\p{N}])${Regex.escape(text)}(?![\\p{L}\\p{N}])")
        val line = positions.find { pattern.containsMatchIn(it.tekst) }
        withClue("Missing positioned PDF text: $text") { (line != null) shouldBe true }
        val characters = requireNotNull(line).tegn
        val index = characters.joinToString("") { it.verdi.toString() }.indexOf(text)
        withClue("Missing PDF glyphs: $text") { index shouldBeGreaterThan -1 }
        return characters[index]
    }

    private fun kontrollerArtikkelavstand(positions: List<PdfLinje>, number: String, name: String) {
        withClue("Article spacing for $number, $name") {
            val article = finnTekst(positions, number)
            val product = finnTekst(positions, name)
            for (position in listOf(article.posisjon, product.posisjon)) {
                abs(position.fontSize - 10.0) shouldBeLessThanOrEqual 0.05
                position.font.name shouldContain "Semibold"
            }
            product.side shouldBe article.side
            abs(product.posisjon.yDirAdj - article.posisjon.yDirAdj).toDouble() shouldBeLessThanOrEqual 0.5
            val numberWidth = article.posisjon.font.getStringWidth(number) / 1000 * article.posisjon.fontSize
            val gap = (product.posisjon.xDirAdj - article.posisjon.xDirAdj - numberWidth).toDouble()
            gap shouldBeGreaterThanOrEqual 4.0
            gap shouldBeLessThanOrEqual 8.0
        }
    }

    private fun data(name: String): Map<String, Any?> = jsonMapper.readValue(json(name))

    private fun json(name: String): String =
        javaClass.inputStream("/soknad/$name.json").bufferedReader().use { it.readText() }

    private suspend fun lagPdf(html: String): ByteArray = ByteArrayOutputStream().use {
        pdfService.lagPdf(html, it)
        it.toByteArray()
    }
}

private fun FormBuilder.appendPdf(name: String, value: ByteArray) = append("name", value, Headers.build {
    append(HttpHeaders.ContentType, ContentType.Application.Pdf.toString())
    append(HttpHeaders.ContentDisposition, "filename=\"$name.pdf\"")
})
