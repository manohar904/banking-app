package com.bank.gateway;

import com.google.zxing.BarcodeFormat;
import com.google.zxing.EncodeHintType;
import com.google.zxing.WriterException;
import com.google.zxing.common.BitMatrix;
import com.google.zxing.qrcode.QRCodeWriter;
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel;
import java.util.Map;
import java.util.regex.Pattern;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Draws a "pay me" QR code as an SVG picture. The page builds the link itself (this site's address,
 * "#pay=" and the account number, perhaps with an amount), because only the browser knows the address it
 * was opened at; this only draws it. Only such links are drawn, so this can't be used to make QR codes
 * pointing anywhere else. Handled here, for signed-in people only, rather than forwarded to a service.
 */
@RestController
public class PayQrController {

    /** A link to this app with an account number and, if given, an amount: what the page sends. */
    static final Pattern PAY_LINK = Pattern.compile(
            "https?://[A-Za-z0-9.-]{1,253}(:\\d{1,5})?/#pay=\\d{12}(&amount=\\d{1,17}(\\.\\d{1,2})?)?");

    private static final int QUIET_ZONE = 4;

    @GetMapping("/api/pay-qr")
    ResponseEntity<?> draw(@RequestParam String link) {
        if (!PAY_LINK.matcher(link).matches()) {
            return ResponseEntity.badRequest().body(ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST,
                    "Only links to pay an account in this app can be drawn."));
        }
        return ResponseEntity.ok()
                .contentType(MediaType.valueOf("image/svg+xml"))
                .cacheControl(CacheControl.noStore())
                .body(svg(link));
    }

    /** The code as squares on a white background, one unit per module, so it scales without blurring. */
    static String svg(String text) {
        BitMatrix matrix;
        try {
            matrix = new QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 0, 0,
                    Map.of(EncodeHintType.ERROR_CORRECTION, ErrorCorrectionLevel.M, EncodeHintType.MARGIN, 0));
        } catch (WriterException e) {
            throw new IllegalStateException("The link could not be drawn as a QR code.", e);
        }
        int size = matrix.getWidth() + QUIET_ZONE * 2;
        StringBuilder path = new StringBuilder();
        for (int y = 0; y < matrix.getHeight(); y++) {
            for (int x = 0; x < matrix.getWidth(); x++) {
                if (matrix.get(x, y)) {
                    path.append('M').append(x + QUIET_ZONE).append(' ').append(y + QUIET_ZONE).append("h1v1h-1z");
                }
            }
        }
        return """
                <svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 %1$d %1$d" shape-rendering="crispEdges">\
                <rect width="%1$d" height="%1$d" fill="#fff"/><path fill="#000" d="%2$s"/></svg>"""
                .formatted(size, path);
    }
}
