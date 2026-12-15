package com.bank.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.zxing.BinaryBitmap;
import com.google.zxing.RGBLuminanceSource;
import com.google.zxing.common.HybridBinarizer;
import com.google.zxing.qrcode.QRCodeReader;
import java.util.Arrays;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

class PayQrControllerTest {

    private static final Pattern SIZE = Pattern.compile("viewBox=\"0 0 (\\d+) \\d+\"");
    private static final Pattern MODULE = Pattern.compile("M(\\d+) (\\d+)h1v1h-1z");
    private static final int SCALE = 6;

    @Test
    void theDrawnCodeScansBackToTheLink() throws Exception {
        String link = "https://manohar.example.ts.net/#pay=123456789012&amount=12.50";

        assertThat(scan(PayQrController.svg(link))).isEqualTo(link);
    }

    @Test
    void onlyPayLinksToAnAccountAreAccepted() {
        assertThat(PayQrController.PAY_LINK.matcher("https://localhost:8443/#pay=123456789012").matches()).isTrue();
        assertThat(PayQrController.PAY_LINK.matcher("http://bank/#pay=123456789012&amount=5").matches()).isTrue();
        assertThat(PayQrController.PAY_LINK.matcher("https://bank/#pay=12345").matches()).isFalse();
        assertThat(PayQrController.PAY_LINK.matcher("https://bank/#pay=123456789012&amount=1.234").matches()).isFalse();
        assertThat(PayQrController.PAY_LINK.matcher("https://bank/login#pay=123456789012").matches()).isFalse();
        assertThat(PayQrController.PAY_LINK.matcher("javascript:alert(1)//#pay=123456789012").matches()).isFalse();
        assertThat(PayQrController.PAY_LINK.matcher("https://bank/#pay=123456789012\"><script>").matches()).isFalse();
    }

    /** Turns the SVG's squares back into pixels and reads them as a camera would. */
    private static String scan(String svg) throws Exception {
        Matcher size = SIZE.matcher(svg);
        assertThat(size.find()).isTrue();
        int modules = Integer.parseInt(size.group(1));
        int width = modules * SCALE;
        int[] pixels = new int[width * width];
        Arrays.fill(pixels, 0xFFFFFFFF);
        Matcher module = MODULE.matcher(svg);
        while (module.find()) {
            int x = Integer.parseInt(module.group(1));
            int y = Integer.parseInt(module.group(2));
            for (int dy = 0; dy < SCALE; dy++) {
                for (int dx = 0; dx < SCALE; dx++) {
                    pixels[(y * SCALE + dy) * width + x * SCALE + dx] = 0xFF000000;
                }
            }
        }
        BinaryBitmap bitmap = new BinaryBitmap(new HybridBinarizer(new RGBLuminanceSource(width, width, pixels)));
        return new QRCodeReader().decode(bitmap).getText();
    }
}
