package com.professionull.presoma.contracts;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.text.Normalizer;
import java.util.regex.Pattern;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.MemoryCacheImageInputStream;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.pdfbox.cos.COSArray;
import org.apache.pdfbox.cos.COSBase;
import org.apache.pdfbox.cos.COSDictionary;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.cos.COSObject;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.encryption.InvalidPasswordException;

final class ContractFileFormat {
    private static final int PDF_PAGE_LIMIT = 20;

    private ContractFileFormat() {}

    static void verify(String contentType, byte[] data) {
        if (ContractUploadService.PDF.equals(contentType)) {
            verifyPdf(data, false);
            return;
        }
        verifyImage(contentType, data);
    }

    private static final Pattern RESIDENT_ID = Pattern.compile(
            "(?<![0-9])[0-9]{2}(?:0[1-9]|1[0-2])(?:0[1-9]|[12][0-9]|3[01])\\s*[\\p{Pd}−]?\\s*[0-9]{7}(?![0-9])");
    private static final Pattern SPACING = Pattern.compile("[\\s\\p{Z}\\p{Cf}]+");

    static void verifyRegistry(byte[] data) {
        verifyPdf(data, true);
    }

    private static void checkMasking(PDDocument pdf) throws IOException {
        var stripper = new PDFTextStripper();
        for (int page = 1; page <= pdf.getNumberOfPages(); page++) {
            stripper.setStartPage(page);
            stripper.setEndPage(page);
            String text = Normalizer.normalize(stripper.getText(pdf), Normalizer.Form.NFKC);
            String compact = SPACING.matcher(text).replaceAll("");
            if (compact.isEmpty()) {
                throw UploadException.invalidFile("REGISTRY_TEXT_REQUIRED",
                        "모든 페이지에 읽을 수 있는 텍스트가 있는 등기부 PDF를 올려 주세요.");
            }
            if (RESIDENT_ID.matcher(text).find() || RESIDENT_ID.matcher(compact).find()) {
                throw UploadException.invalidFile("REGISTRY_MASKING_REQUIRED",
                        "주민등록번호를 마스킹한 후 다시 올려 주세요.");
            }
        }
    }

    private static void verifyPdf(byte[] data, boolean registry) {
        if (data.length < 5 || data[0] != '%' || data[1] != 'P' || data[2] != 'D' || data[3] != 'F' || data[4] != '-') {
            throw UploadException.unsupportedType();
        }
        try (PDDocument pdf = Loader.loadPDF(data)) {
            if (pdf.isEncrypted()) {
                throw encryptedPdf();
            }
            verifyPageLimit(pdf.getPages().getCOSObject());
            if (registry) checkMasking(pdf);
        } catch (InvalidPasswordException exception) {
            throw encryptedPdf();
        } catch (IOException exception) {
            throw unreadableFile();
        }
    }

    private static void verifyPageLimit(COSDictionary root) {
        // Traverse actual page nodes without trusting /Count or expanding the entire tree at once.
        Deque<Iterator<COSBase>> pending = new ArrayDeque<>();
        pending.push(List.<COSBase>of(root).iterator());
        Set<COSDictionary> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        int pages = 0;
        while (!pending.isEmpty()) {
            Iterator<COSBase> children = pending.peek();
            if (!children.hasNext()) {
                pending.pop();
                continue;
            }

            COSBase entry = children.next();
            COSBase value = entry instanceof COSObject reference ? reference.getObject() : entry;
            if (!(value instanceof COSDictionary node) || !visited.add(node)) {
                throw unreadableFile();
            }
            COSName type = node.getCOSName(COSName.TYPE);
            if (COSName.PAGE.equals(type)) {
                if (++pages > PDF_PAGE_LIMIT) {
                    throw UploadException.invalidFile("PAGE_LIMIT_EXCEEDED", "PDF는 20쪽까지 올릴 수 있어요.");
                }
            } else if (COSName.PAGES.equals(type) && node.getDictionaryObject(COSName.KIDS) instanceof COSArray kids) {
                pending.push(kids.iterator());
            } else {
                throw unreadableFile();
            }
        }
        if (pages == 0) {
            throw unreadableFile();
        }
    }

    private static void verifyImage(String contentType, byte[] data) {
        try (var stream = new MemoryCacheImageInputStream(new ByteArrayInputStream(data))) {
            var candidates = ImageIO.getImageReaders(stream);
            if (!candidates.hasNext()) {
                throw UploadException.unsupportedType();
            }
            ImageReader reader = candidates.next();
            try {
                if (!contentType.equals("image/" + reader.getFormatName().toLowerCase(Locale.ROOT))) {
                    throw UploadException.unsupportedType();
                }
                reader.setInput(stream, true, true);
                // Decode a subsampled image to validate it without allocating a full-size bitmap.
                int stride = Math.max(1, Math.max(reader.getWidth(0), reader.getHeight(0)) / 1024);
                var params = reader.getDefaultReadParam();
                params.setSourceSubsampling(stride, stride, 0, 0);
                reader.read(0, params);
            } finally {
                reader.dispose();
            }
        } catch (IOException | IllegalArgumentException exception) {
            throw unreadableFile();
        }
    }

    private static UploadException encryptedPdf() {
        return UploadException.invalidFile("ENCRYPTED_PDF", "암호를 해제한 PDF를 올려 주세요.");
    }

    private static UploadException unreadableFile() {
        return UploadException.invalidFile("INVALID_FILE", "파일 내용을 읽을 수 없어요.");
    }
}
