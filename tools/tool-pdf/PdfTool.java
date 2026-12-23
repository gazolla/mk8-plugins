///usr/bin/env jbang "$0" "$@" ; exit $?
//JAVA 26+
//DEPS com.fasterxml.jackson.core:jackson-databind:2.17.2
//DEPS com.fasterxml.jackson.datatype:jackson-datatype-jsr310:2.17.2
//DEPS org.apache.pdfbox:pdfbox:3.0.8
//DEPS org.bouncycastle:bcprov-jdk18on:1.87
//DEPS org.bouncycastle:bcpkix-jdk18on:1.87
//SOURCES ../../../../kernel/KernelEvent.java
//SOURCES ../../../../kernel/interceptors/plugin/PluginConfig.java
//SOURCES ../../../../kernel/interceptors/plugin/PluginBase.java
//SOURCES ../../helpers/Workspace.java
//SOURCES ../../helpers/SecretClient.java
//SOURCES ../../helpers/Net.java
//SOURCES ../../helpers/ToolKit.java
//SOURCES ../../helpers/ApiClient.java

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.awt.image.BufferedImage;
import java.io.*;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.*;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.util.*;
import javax.imageio.ImageIO;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.io.RandomAccessReadBuffer;
import org.apache.pdfbox.multipdf.PDFMergerUtility;
import org.apache.pdfbox.multipdf.Splitter;
import org.apache.pdfbox.pdmodel.*;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.apache.pdfbox.pdmodel.graphics.PDXObject;
import org.apache.pdfbox.pdmodel.graphics.image.PDImageXObject;
import org.apache.pdfbox.pdmodel.interactive.digitalsignature.PDSignature;
import org.apache.pdfbox.pdmodel.interactive.digitalsignature.SignatureOptions;
import org.apache.pdfbox.pdmodel.interactive.form.PDAcroForm;
import org.apache.pdfbox.pdmodel.interactive.form.PDCheckBox;
import org.apache.pdfbox.pdmodel.interactive.form.PDField;
import org.apache.pdfbox.rendering.ImageType;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.apache.pdfbox.text.PDFTextStripper;
import org.bouncycastle.cert.X509CertificateHolder;
import org.bouncycastle.cert.jcajce.JcaCertStore;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cms.*;
import org.bouncycastle.cms.jcajce.JcaSignerInfoGeneratorBuilder;
import org.bouncycastle.cms.jcajce.JcaSimpleSignerInfoVerifierBuilder;
import org.bouncycastle.jce.provider.BouncyCastleProvider;
import org.bouncycastle.operator.ContentSigner;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import org.bouncycastle.operator.jcajce.JcaDigestCalculatorProviderBuilder;
import org.bouncycastle.util.Store;

/**
 * PdfTool — native Apache PDFBox 3.0 + BouncyCastle PDF utility (zero external binaries).
 *
 * Capabilities:
 *   tool.pdf.inspect — page count, metadata, AcroForm fields, signature presence & scanned heuristic
 *   tool.pdf.extract — extract text per page (with scanned-page detection) or render pages to PNG for tool-vision
 *   tool.pdf.edit    — merge, split, fill AcroForm templates, stamp footers/notices (guarded)
 *   tool.pdf.sign    — PKCS#12 PAdES digital signature (ETSI.CAdES.detached, guarded/sensitive) & CMS integrity verify
 */
public class PdfTool {

    static final String PREFIX = "capability.tool.pdf.";
    static volatile PluginConfig config;

    static {
        if (Security.getProvider(BouncyCastleProvider.PROVIDER_NAME) == null) {
            Security.addProvider(new BouncyCastleProvider());
        }
    }

    static final Map<String, ToolKit.CapHandler> ROUTES = Map.of(
            PREFIX + "inspect", PdfTool::inspect,
            PREFIX + "extract", PdfTool::extract,
            PREFIX + "edit",    PdfTool::edit,
            PREFIX + "sign",    PdfTool::sign
    );

    public static void main(String[] args) throws Exception {
        config = PluginConfig.load("plugin.json");
        PluginBase.run("plugin.json", KernelEvent.DEFAULT_SOCKET, PdfTool::handle);
    }

    static void handle(String json, OutputStream out) throws Exception {
        config = ToolKit.ensureConfig(config);
        ToolKit.dispatch(json, out, config, ROUTES);
    }

    // ── inspect ───────────────────────────────────────────────────────────────

    static Object inspect(JsonNode in, KernelEvent ev, OutputStream out) throws Exception {
        Path file = resolveExistingPdf(ToolKit.reqStr(in, "file"));
        byte[] raw = readPdfBytes(file);

        try (PDDocument doc = openDoc(raw, in, ev)) {
            ObjectNode res = ToolKit.resultEnvelope("tool-pdf", ToolKit.UNTRUSTED_DATA_NOTE);
            res.put("file", relDisplay(file));
            res.put("bytes", raw.length);
            res.put("pages", doc.getNumberOfPages());
            res.put("pdfVersion", doc.getVersion());
            res.put("encrypted", doc.isEncrypted());

            PDDocumentInformation info = doc.getDocumentInformation();
            ObjectNode meta = res.putObject("metadata");
            putNonBlank(meta, "title", info.getTitle());
            putNonBlank(meta, "author", info.getAuthor());
            putNonBlank(meta, "subject", info.getSubject());
            putNonBlank(meta, "creator", info.getCreator());
            putNonBlank(meta, "producer", info.getProducer());

            PDAcroForm form = doc.getDocumentCatalog().getAcroForm();
            ArrayNode fieldsOut = res.putArray("acroFormFields");
            if (form != null) {
                for (PDField f : form.getFieldTree()) {
                    ObjectNode row = fieldsOut.addObject();
                    row.put("name", f.getFullyQualifiedName());
                    row.put("type", f.getClass().getSimpleName());
                    row.put("value", ToolKit.cut(f.getValueAsString(), 300));
                    row.put("readOnly", f.isReadOnly());
                }
            }

            ArrayNode sigsOut = verifySignaturesInMemory(doc, raw);
            res.set("signatures", sigsOut);
            res.put("signatureCount", sigsOut.size());

            int samplePages = Math.min(3, doc.getNumberOfPages());
            boolean likelyScanned = false;
            if (samplePages > 0) {
                PDFTextStripper stripper = new PDFTextStripper();
                stripper.setStartPage(1);
                stripper.setEndPage(samplePages);
                String sample = stripper.getText(doc).strip();
                int threshold = ToolKit.cfgInt(config, "scannedCharThreshold", 30, 0, 1000) * samplePages;
                likelyScanned = sample.length() < threshold && hasAnyImage(doc, samplePages);
            }
            res.put("looksScanned", likelyScanned);
            return res;
        }
    }

    // ── extract ───────────────────────────────────────────────────────────────

    static Object extract(JsonNode in, KernelEvent ev, OutputStream out) throws Exception {
        String op = ToolKit.reqStr(in, "op").toLowerCase(Locale.ROOT);
        if (!Set.of("text", "render_pages").contains(op)) {
            throw new IllegalArgumentException("unsupported extract op: " + op);
        }
        Path file = resolveExistingPdf(ToolKit.reqStr(in, "file"));
        byte[] raw = readPdfBytes(file);

        try (PDDocument doc = openDoc(raw, in, ev)) {
            int totalPages = doc.getNumberOfPages();
            if (totalPages == 0) throw new IllegalArgumentException("PDF has 0 pages");

            int maxExtractCap = "render_pages".equals(op)
                    ? ToolKit.cfgInt(config, "maxPagesPerRender", 10, 1, 50)
                    : ToolKit.cfgInt(config, "maxPagesPerExtract", 50, 1, 200);
            int start = ToolKit.optInt(in, "startPage", 1, 1, totalPages);
            int defaultEnd = Math.min(totalPages, start + maxExtractCap - 1);
            int end = ToolKit.optInt(in, "endPage", defaultEnd, start, totalPages);
            if ((end - start + 1) > maxExtractCap) {
                throw new IllegalArgumentException("page range exceeds limit of " + maxExtractCap + " pages per call");
            }

            ObjectNode res = ToolKit.resultEnvelope("tool-pdf", ToolKit.UNTRUSTED_DATA_NOTE);
            res.put("op", op);
            res.put("file", relDisplay(file));
            res.put("totalPages", totalPages);
            res.put("startPage", start);
            res.put("endPage", end);

            if ("text".equals(op)) {
                int maxCharsCap = ToolKit.cfgInt(config, "maxChars", 20_000, 500, 100_000);
                int maxChars = ToolKit.optInt(in, "maxChars", maxCharsCap, 200, maxCharsCap);
                PDFTextStripper stripper = new PDFTextStripper();
                StringBuilder all = new StringBuilder();
                ArrayNode perPage = res.putArray("pages");
                int totalChars = 0;
                for (int p = start; p <= end; p++) {
                    stripper.setStartPage(p);
                    stripper.setEndPage(p);
                    String txt = stripper.getText(doc).strip();
                    totalChars += txt.length();
                    ObjectNode pNode = perPage.addObject();
                    pNode.put("page", p);
                    pNode.put("chars", txt.length());
                    pNode.put("text", ToolKit.cut(txt, Math.max(500, maxChars / Math.max(1, end - start + 1))));
                    if (!txt.isEmpty()) {
                        if (!all.isEmpty()) all.append("\n\n");
                        all.append("--- Page ").append(p).append(" ---\n").append(txt);
                    }
                }
                int threshold = ToolKit.cfgInt(config, "scannedCharThreshold", 30, 0, 1000) * (end - start + 1);
                boolean hasImg = hasAnyImageRange(doc, start - 1, end);
                boolean looksScanned = totalChars == 0 || (totalChars < threshold && hasImg);
                res.put("extractedChars", totalChars);
                res.put("looksScanned", looksScanned);
                if (looksScanned) {
                    res.put("nextHint", "Low selectable text detected — call tool.pdf.extract with op='render_pages' and pass outputFiles to tool.vision.extract");
                }
                res.put("text", ToolKit.cut(all.toString(), maxChars));
                return res;
            }

            int maxDpi = ToolKit.cfgInt(config, "maxDpi", 300, 72, 600);
            int defDpi = ToolKit.cfgInt(config, "defaultDpi", 150, 72, maxDpi);
            int dpi = ToolKit.optInt(in, "dpi", defDpi, 72, maxDpi);
            boolean announce = ToolKit.optBool(in, "announce", false);

            String baseName = stripExt(file.getFileName().toString());
            String defOutDir = "_pdf_pages/" + baseName;
            String outDirRel = ToolKit.optStr(in, "outputDir", defOutDir);
            Path outDir = resolveWorkspaceDir(outDirRel);
            Files.createDirectories(outDir);

            PDFRenderer renderer = new PDFRenderer(doc);
            ArrayNode outFiles = res.putArray("outputFiles");
            Path areaRoot = areaRootFor(file);
            for (int p = start; p <= end; p++) {
                BufferedImage img = renderer.renderImageWithDPI(p - 1, dpi, ImageType.RGB);
                Path png = outDir.resolve("page-" + p + ".png").normalize();
                if (!png.startsWith(areaRoot)) throw new SecurityException("output escaped workspace: " + png);
                Path tmp = Files.createTempFile(outDir, ".page-" + p + "-", ".tmp");
                try {
                    ImageIO.write(img, "png", tmp.toFile());
                    Workspace.copyAtomic(tmp, png);
                } finally {
                    Files.deleteIfExists(tmp);
                }
                if (announce && out != null) Workspace.announce(png, ev, "tool-pdf", out);
                outFiles.add(relPath(areaRoot, png));
            }
            res.put("dpi", dpi);
            res.put("renderedCount", outFiles.size());
            return res;
        }
    }

    // ── edit ──────────────────────────────────────────────────────────────────

    static Object edit(JsonNode in, KernelEvent ev, OutputStream out) throws Exception {
        String op = ToolKit.reqStr(in, "op").toLowerCase(Locale.ROOT);
        if (!Set.of("merge", "split", "fill_form", "stamp").contains(op)) {
            throw new IllegalArgumentException("unsupported edit op: " + op);
        }
        boolean announce = ToolKit.optBool(in, "announce", true);
        ObjectNode res = ToolKit.resultEnvelope("tool-pdf", ToolKit.UNTRUSTED_DATA_NOTE);
        res.put("op", op);

        if ("merge".equals(op)) {
            List<String> fileArgs = ToolKit.optStrList(in, "files");
            if (fileArgs.size() < 2) throw new IllegalArgumentException("files must contain at least 2 workspace PDFs");
            Path outPdf = resolveWritablePdf(ToolKit.reqStr(in, "output"));
            PDFMergerUtility merger = new PDFMergerUtility();
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            for (String f : fileArgs) {
                Path src = resolveExistingPdf(f);
                merger.addSource(new RandomAccessReadBuffer(readPdfBytes(src)));
            }
            merger.setDestinationStream(buf);
            merger.mergeDocuments(null);
            writeAtomicBytes(outPdf, buf.toByteArray());
            if (announce && out != null) Workspace.announce(outPdf, ev, "tool-pdf", out);
            res.put("output", relDisplay(outPdf));
            res.put("mergedCount", fileArgs.size());
            return res;
        }

        Path src = resolveExistingPdf(ToolKit.reqStr(in, "file"));
        Path outPdf = resolveWritablePdf(ToolKit.reqStr(in, "output"));
        if (src.equals(outPdf)) throw new IllegalArgumentException("output must not overwrite the source file directly");
        byte[] raw = readPdfBytes(src);

        try (PDDocument doc = openDoc(raw, in, ev)) {
            if ("split".equals(op)) {
                int total = doc.getNumberOfPages();
                int start = ToolKit.optInt(in, "startPage", 1, 1, total);
                int end = ToolKit.optInt(in, "endPage", start, start, total);
                Splitter splitter = new Splitter();
                splitter.setStartPage(start);
                splitter.setEndPage(end);
                splitter.setSplitAtPage(end - start + 1);
                List<PDDocument> parts = splitter.split(doc);
                try (PDDocument slice = parts.get(0)) {
                    saveDocumentAtomic(slice, outPdf);
                    res.put("pages", slice.getNumberOfPages());
                } finally {
                    for (PDDocument p : parts) try { p.close(); } catch (Exception ignored) {}
                }
            } else if ("fill_form".equals(op)) {
                JsonNode fields = in.path("fields");
                if (!fields.isObject() || fields.isEmpty()) {
                    throw new IllegalArgumentException("fields object is required for fill_form");
                }
                PDAcroForm form = doc.getDocumentCatalog().getAcroForm();
                if (form == null) throw new IllegalStateException("source PDF does not contain an AcroForm");
                int updated = 0;
                for (var it = fields.fields(); it.hasNext(); ) {
                    var entry = it.next();
                    PDField field = form.getField(entry.getKey());
                    if (field == null) throw new IllegalArgumentException("AcroForm field not found: " + entry.getKey());
                    if (field instanceof PDCheckBox cb) {
                        if (entry.getValue().asBoolean(false)) cb.check();
                        else cb.unCheck();
                    } else {
                        field.setValue(entry.getValue().asText(""));
                    }
                    updated++;
                }
                if (ToolKit.optBool(in, "flatten", false)) form.flatten();
                saveDocumentAtomic(doc, outPdf);
                res.put("updatedFields", updated);
            } else {
                String stampText = ToolKit.reqStr(in, "stampText");
                PDType1Font font = new PDType1Font(Standard14Fonts.FontName.HELVETICA_BOLD);
                int stamped = 0;
                for (PDPage page : doc.getPages()) {
                    PDRectangle box = page.getCropBox();
                    try (PDPageContentStream cs = new PDPageContentStream(
                            doc, page, PDPageContentStream.AppendMode.APPEND, true, true)) {
                        cs.beginText();
                        cs.setFont(font, 9);
                        cs.newLineAtOffset(box.getLowerLeftX() + 36, box.getLowerLeftY() + 20);
                        cs.showText(ToolKit.cut(stampText.replaceAll("[\\r\\n]+", " "), 120));
                        cs.endText();
                    }
                    stamped++;
                }
                saveDocumentAtomic(doc, outPdf);
                res.put("stampedPages", stamped);
            }
        }
        if (announce && out != null) Workspace.announce(outPdf, ev, "tool-pdf", out);
        res.put("output", relDisplay(outPdf));
        return res;
    }

    // ── sign / verify ─────────────────────────────────────────────────────────

    static Object sign(JsonNode in, KernelEvent ev, OutputStream out) throws Exception {
        String op = ToolKit.reqStr(in, "op").toLowerCase(Locale.ROOT);
        if (!Set.of("sign", "verify").contains(op)) {
            throw new IllegalArgumentException("unsupported sign op: " + op);
        }
        Path file = resolveExistingPdf(ToolKit.reqStr(in, "file"));
        byte[] raw = readPdfBytes(file);

        if ("verify".equals(op)) {
            try (PDDocument doc = openDoc(raw, in, ev)) {
                ArrayNode sigs = verifySignaturesInMemory(doc, raw);
                ObjectNode res = ToolKit.resultEnvelope("tool-pdf", ToolKit.UNTRUSTED_DATA_NOTE);
                res.put("op", "verify");
                res.put("file", relDisplay(file));
                res.put("signed", !sigs.isEmpty());
                res.put("signatureCount", sigs.size());
                boolean allIntact = !sigs.isEmpty();
                for (JsonNode s : sigs) {
                    if (!s.path("intact").asBoolean(false) || !s.path("coversWholeDocument").asBoolean(false)) {
                        allIntact = false;
                        break;
                    }
                }
                res.put("allCryptographicallyIntact", allIntact);
                res.set("signatures", sigs);
                return res;
            }
        }

        String outArg = ToolKit.optStr(in, "output", "");
        Path outPdf = outArg.isEmpty()
                ? deriveSignedOutput(file)
                : resolveWritablePdf(outArg);
        if (file.equals(outPdf)) throw new IllegalArgumentException("output must not overwrite the source file");

        KeyMaterial km = loadPkcs12(in, ev);
        X509Certificate leaf = (X509Certificate) km.chain()[0];
        String reason = ToolKit.optStr(in, "reason", ToolKit.cfgStr(config, "defaultSignatureReason", null, "Approved via Kiwi"));
        String location = ToolKit.optStr(in, "location", ToolKit.cfgStr(config, "defaultSignatureLocation", null, ""));
        String contact = ToolKit.optStr(in, "contact", "");
        String tsaUrl = ToolKit.optStr(in, "tsaUrl", ToolKit.cfgStr(config, "tsaUrl", "PDF_TSA_URL", ""));
        if (!tsaUrl.isEmpty()) Net.requirePublic(URI.create(tsaUrl));
        boolean announce = ToolKit.optBool(in, "announce", true);

        ByteArrayOutputStream signedBytes = new ByteArrayOutputStream();
        try (PDDocument doc = openDoc(raw, in, ev)) {
            PDSignature sig = new PDSignature();
            sig.setFilter(PDSignature.FILTER_ADOBE_PPKLITE);
            sig.setSubFilter(PDSignature.SUBFILTER_ETSI_CADES_DETACHED);
            sig.setName(leaf.getSubjectX500Principal().getName());
            if (!reason.isEmpty()) sig.setReason(reason);
            if (!location.isEmpty()) sig.setLocation(location);
            if (!contact.isEmpty()) sig.setContactInfo(contact);
            sig.setSignDate(Calendar.getInstance());

            try (SignatureOptions sigOpts = new SignatureOptions()) {
                sigOpts.setPreferredSignatureSize(SignatureOptions.DEFAULT_SIGNATURE_SIZE);
                doc.addSignature(sig, contentStream -> signCms(contentStream.readAllBytes(), km.key(), km.chain()), sigOpts);
                doc.saveIncremental(signedBytes);
            }
        }

        writeAtomicBytes(outPdf, signedBytes.toByteArray());
        if (announce && out != null) Workspace.announce(outPdf, ev, "tool-pdf", out);

        ObjectNode res = ToolKit.resultEnvelope("tool-pdf", ToolKit.UNTRUSTED_DATA_NOTE);
        res.put("op", "sign");
        res.put("file", relDisplay(file));
        res.put("output", relDisplay(outPdf));
        res.put("subFilter", "ETSI.CAdES.detached");
        res.put("signer", leaf.getSubjectX500Principal().getName());
        res.put("issuer", leaf.getIssuerX500Principal().getName());
        res.put("validUntil", leaf.getNotAfter().toInstant().toString());
        if (!tsaUrl.isEmpty()) res.put("tsaUrlNote", "TSA requested only when custom TSA client configured");
        return res;
    }

    // ── Cryptography helpers ──────────────────────────────────────────────────

    record KeyMaterial(PrivateKey key, Certificate[] chain) {}

    static KeyMaterial loadPkcs12(JsonNode in, KernelEvent ev) throws Exception {
        String passStr = ApiClient.resolveSecret("PDF_KEYSTORE_PASSWORD", ev.sessionId());
        if (passStr == null) throw new IllegalStateException("PDF_KEYSTORE_PASSWORD is not set in the vault");
        String keyPassStr = ApiClient.resolveSecret("PDF_KEY_PASSWORD", ev.sessionId());
        char[] ksPass = passStr.toCharArray();
        char[] keyPass = (keyPassStr != null ? keyPassStr : passStr).toCharArray();

        byte[] p12Bytes;
        String explicitKs = ToolKit.optStr(in, "keystoreFile", "");
        String b64 = ApiClient.resolveSecret("PDF_KEYSTORE_B64", ev.sessionId());
        String envKs = ToolKit.cfgStr(config, "defaultKeystorePath", "PDF_KEYSTORE_PATH", "");

        if (!explicitKs.isEmpty()) {
            Path p = Workspace.resolve(ToolKit.CURRENT_PAYLOAD.get(), explicitKs);
            if (!Files.isRegularFile(p)) throw new IllegalArgumentException("keystore file not found: " + explicitKs);
            p12Bytes = Files.readAllBytes(p);
        } else if (b64 != null) {
            p12Bytes = Base64.getDecoder().decode(b64.replaceAll("\\s+", ""));
        } else if (!envKs.isEmpty()) {
            Path p = Path.of(envKs).toAbsolutePath().normalize();
            if (!Files.isRegularFile(p)) throw new IllegalArgumentException("configured PDF_KEYSTORE_PATH not found");
            p12Bytes = Files.readAllBytes(p);
        } else {
            throw new IllegalStateException("PKCS#12 keystore missing: store PDF_KEYSTORE_B64 in the vault, pass keystoreFile, or set PDF_KEYSTORE_PATH");
        }

        KeyStore ks = KeyStore.getInstance("PKCS12");
        try (InputStream is = new ByteArrayInputStream(p12Bytes)) {
            ks.load(is, ksPass);
        }

        String alias = ToolKit.optStr(in, "alias", "");
        if (alias.isEmpty()) {
            Enumeration<String> aliases = ks.aliases();
            while (aliases.hasMoreElements()) {
                String a = aliases.nextElement();
                if (ks.isKeyEntry(a)) { alias = a; break; }
            }
        }
        if (alias.isEmpty() || !ks.isKeyEntry(alias)) {
            throw new IllegalStateException("no private key entry found in PKCS#12 keystore");
        }
        PrivateKey key = (PrivateKey) ks.getKey(alias, keyPass);
        Certificate[] chain = ks.getCertificateChain(alias);
        if (key == null || chain == null || chain.length == 0) {
            throw new IllegalStateException("incomplete key/certificate chain for alias " + alias);
        }
        return new KeyMaterial(key, chain);
    }

    static byte[] signCms(byte[] content, PrivateKey key, Certificate[] chain) throws IOException {
        try {
            X509Certificate leaf = (X509Certificate) chain[0];
            String sigAlg = key.getAlgorithm().equalsIgnoreCase("EC") ? "SHA256withECDSA" : "SHA256withRSA";
            ContentSigner signer = new JcaContentSignerBuilder(sigAlg)
                    .setProvider(BouncyCastleProvider.PROVIDER_NAME).build(key);
            CMSSignedDataGenerator gen = new CMSSignedDataGenerator();
            gen.addSignerInfoGenerator(new JcaSignerInfoGeneratorBuilder(
                    new JcaDigestCalculatorProviderBuilder().setProvider(BouncyCastleProvider.PROVIDER_NAME).build())
                    .build(signer, leaf));
            gen.addCertificates(new JcaCertStore(Arrays.asList(chain)));
            CMSSignedData signed = gen.generate(new CMSProcessableByteArray(content), false);
            return signed.getEncoded();
        } catch (Exception e) {
            throw new IOException("CMS signature creation failed: " + ToolKit.safeMsg(e), e);
        }
    }

    static ArrayNode verifySignaturesInMemory(PDDocument doc, byte[] pdfBytes) {
        ArrayNode arr = KernelEvent.MAPPER.createArrayNode();
        try {
            for (PDSignature sig : doc.getSignatureDictionaries()) {
                ObjectNode s = arr.addObject();
                putNonBlank(s, "name", sig.getName());
                putNonBlank(s, "reason", sig.getReason());
                putNonBlank(s, "location", sig.getLocation());
                putNonBlank(s, "filter", sig.getFilter());
                putNonBlank(s, "subFilter", sig.getSubFilter());
                if (sig.getSignDate() != null) s.put("signDate", sig.getSignDate().toInstant().toString());

                int[] br = sig.getByteRange();
                boolean coversWhole = br != null && br.length == 4 && br[0] == 0
                        && (br[2] + br[3]) == pdfBytes.length;
                s.put("coversWholeDocument", coversWhole);

                boolean intact = false;
                String error = "";
                try {
                    byte[] signedContent = sig.getSignedContent(pdfBytes);
                    byte[] cmsBytes = sig.getContents(pdfBytes);
                    org.bouncycastle.asn1.cms.ContentInfo contentInfo;
                    try (var asn1 = new org.bouncycastle.asn1.ASN1InputStream(cmsBytes)) {
                        contentInfo = org.bouncycastle.asn1.cms.ContentInfo.getInstance(asn1.readObject());
                    }
                    CMSSignedData cms = new CMSSignedData(new CMSProcessableByteArray(signedContent), contentInfo);
                    Store<X509CertificateHolder> certs = cms.getCertificates();
                    SignerInformationStore signers = cms.getSignerInfos();
                    boolean allOk = !signers.getSigners().isEmpty();
                    for (SignerInformation si : signers.getSigners()) {
                        @SuppressWarnings("unchecked")
                        Collection<X509CertificateHolder> matches = certs.getMatches(si.getSID());
                        if (matches.isEmpty()) { allOk = false; break; }
                        X509CertificateHolder holder = matches.iterator().next();
                        X509Certificate cert = new JcaX509CertificateConverter()
                                .setProvider(BouncyCastleProvider.PROVIDER_NAME).getCertificate(holder);
                        if (!si.verify(new JcaSimpleSignerInfoVerifierBuilder()
                                .setProvider(BouncyCastleProvider.PROVIDER_NAME).build(cert))) {
                            allOk = false;
                            break;
                        }
                        s.put("certificateSubject", cert.getSubjectX500Principal().getName());
                        s.put("certificateIssuer", cert.getIssuerX500Principal().getName());
                        s.put("certificateNotAfter", cert.getNotAfter().toInstant().toString());
                    }
                    intact = allOk;
                } catch (Exception e) {
                    error = ToolKit.safeMsg(e);
                }
                s.put("intact", intact);
                if (!error.isEmpty()) s.put("verifyError", error);
            }
        } catch (Exception e) {
            ObjectNode err = arr.addObject();
            err.put("intact", false);
            err.put("verifyError", ToolKit.safeMsg(e));
        }
        return arr;
    }

    // ── Workspace & PDF helpers ───────────────────────────────────────────────

    static PDDocument openDoc(byte[] raw, JsonNode in, KernelEvent ev) throws IOException {
        String explicit = ToolKit.optStr(in, "password", "");
        if (!explicit.isEmpty()) return Loader.loadPDF(raw, explicit);
        try {
            return Loader.loadPDF(raw);
        } catch (org.apache.pdfbox.pdmodel.encryption.InvalidPasswordException e) {
            String fallback = ApiClient.resolveSecret("PDF_DOCUMENT_PASSWORD", ev.sessionId());
            if (fallback != null) return Loader.loadPDF(raw, fallback);
            throw e;
        }
    }

    static byte[] readPdfBytes(Path p) throws IOException {
        long max = ToolKit.cfgLong(config, "maxPdfBytes", 52_428_800L, 1024L, 262_144_000L);
        long size = Files.size(p);
        if (size == 0) throw new IllegalArgumentException("PDF file is empty: " + p.getFileName());
        if (size > max) throw new IllegalArgumentException("PDF exceeds maxPdfBytes limit (" + size + " > " + max + ")");
        return Files.readAllBytes(p);
    }

    static Path resolveExistingPdf(String rawPath) throws IOException {
        if (!rawPath.toLowerCase(Locale.ROOT).endsWith(".pdf")) {
            throw new IllegalArgumentException("file must be a .pdf path: " + rawPath);
        }
        JsonNode payload = ToolKit.CURRENT_PAYLOAD.get();
        Path resolved = Workspace.resolve(payload, rawPath);
        Path areaRoot = areaRootForPath(payload, rawPath);
        if (!Files.exists(resolved)) throw new IllegalArgumentException("PDF file not found in workspace: " + rawPath);
        Path real = resolved.toRealPath().normalize();
        if (!real.startsWith(areaRoot)) throw new SecurityException("symlink escapes workspace: " + rawPath);
        if (!Files.isRegularFile(real)) throw new IllegalArgumentException("not a regular file: " + rawPath);
        return real;
    }

    static Path resolveWritablePdf(String rawPath) throws IOException {
        if (!rawPath.toLowerCase(Locale.ROOT).endsWith(".pdf")) {
            throw new IllegalArgumentException("output must end with .pdf: " + rawPath);
        }
        JsonNode payload = ToolKit.CURRENT_PAYLOAD.get();
        Path resolved = Workspace.resolve(payload, rawPath);
        Path areaRoot = areaRootForPath(payload, rawPath);
        if (Files.exists(resolved)) {
            Path real = resolved.toRealPath().normalize();
            if (!real.startsWith(areaRoot)) throw new SecurityException("symlink escapes workspace: " + rawPath);
        } else {
            Path ancestor = resolved.getParent();
            while (ancestor != null && !Files.exists(ancestor)) ancestor = ancestor.getParent();
            if (ancestor != null && !ancestor.toRealPath().normalize().startsWith(areaRoot)) {
                throw new SecurityException("output parent escapes workspace: " + rawPath);
            }
        }
        return resolved;
    }

    static Path resolveWorkspaceDir(String rawDir) throws IOException {
        JsonNode payload = ToolKit.CURRENT_PAYLOAD.get();
        Path resolved = Workspace.resolve(payload, rawDir);
        Path areaRoot = areaRootForPath(payload, rawDir);
        Path ancestor = resolved;
        while (ancestor != null && !Files.exists(ancestor)) ancestor = ancestor.getParent();
        if (ancestor != null && !ancestor.toRealPath().normalize().startsWith(areaRoot)) {
            throw new SecurityException("directory escapes workspace: " + rawDir);
        }
        return resolved;
    }

    static Path deriveSignedOutput(Path src) throws IOException {
        String name = stripExt(src.getFileName().toString()) + "-signed.pdf";
        Path candidate = src.getParent().resolve(name).normalize();
        Path root = areaRootFor(src);
        if (!candidate.startsWith(root)) throw new SecurityException("derived path escapes workspace");
        return candidate;
    }

    static Path areaRootForPath(JsonNode payload, String rawPath) throws IOException {
        Path root = Workspace.locate(payload, rawPath).root().toAbsolutePath().normalize();
        return Files.exists(root) ? root.toRealPath().normalize() : root;
    }

    static Path areaRootFor(Path p) {
        try {
            Path root = Workspace.locate(ToolKit.CURRENT_PAYLOAD.get(), "").root().toAbsolutePath().normalize();
            return Files.exists(root) ? root.toRealPath().normalize() : root;
        } catch (IOException e) {
            return Workspace.ROOT.toAbsolutePath().normalize();
        }
    }

    static void saveDocumentAtomic(PDDocument doc, Path outPdf) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        doc.save(buf);
        writeAtomicBytes(outPdf, buf.toByteArray());
    }

    static void writeAtomicBytes(Path outPdf, byte[] bytes) throws IOException {
        if (outPdf.getParent() != null) Files.createDirectories(outPdf.getParent());
        Path tmp = Files.createTempFile(outPdf.getParent(), "." + outPdf.getFileName(), ".tmp");
        try {
            Files.write(tmp, bytes);
            Workspace.copyAtomic(tmp, outPdf);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    static boolean hasAnyImage(PDDocument doc, int pages) {
        return hasAnyImageRange(doc, 0, pages);
    }

    static boolean hasAnyImageRange(PDDocument doc, int startZeroIdx, int endOneIdx) {
        try {
            int max = Math.min(doc.getNumberOfPages(), endOneIdx);
            for (int i = Math.max(0, startZeroIdx); i < max; i++) {
                PDResources res = doc.getPage(i).getResources();
                if (res == null) continue;
                for (var name : res.getXObjectNames()) {
                    PDXObject xo = res.getXObject(name);
                    if (xo instanceof PDImageXObject) return true;
                }
            }
        } catch (Exception ignored) {}
        return false;
    }

    static String relDisplay(Path p) {
        return relPath(areaRootFor(p), p);
    }

    static String relPath(Path root, Path p) {
        try {
            return root.relativize(p.toAbsolutePath().normalize()).toString().replace('\\', '/');
        } catch (Exception e) {
            return p.getFileName().toString();
        }
    }

    static String stripExt(String name) {
        int dot = name.lastIndexOf('.');
        return dot > 0 ? name.substring(0, dot) : name;
    }

    static void putNonBlank(ObjectNode o, String key, String val) {
        if (val != null && !val.isBlank()) o.put(key, val.strip());
    }
}
