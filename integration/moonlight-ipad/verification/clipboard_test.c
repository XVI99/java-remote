// No live clipboard, account, endpoint or Windows SDK is used.
#include "../JavaRemoteClipboardWire.h"
#include <assert.h>
#include <stdio.h>
#include <stdlib.h>

static void bundle(void) {
    uint8_t data[] = {JRClipText, 4,0,0,0,0,0,0,0,'A',0,0,0,
                      JRClipRTF, 9,0,0,0,0,0,0,0,'{','\\','r','t','f','1','X','}',0};
    JRClipPart parts[JRClipKinds];
    assert(JRClipUnpack(data, sizeof(data), parts));
    assert(parts[JRClipText].size == 4 && parts[JRClipRTF].size == 9);
    for (size_t n = 0; n < sizeof(data); n++)
        if (n != 13) assert(!JRClipUnpack(data, n, parts));
    data[13] = JRClipText;
    assert(!JRClipUnpack(data, sizeof(data), parts));
    data[13] = 7;
    assert(!JRClipUnpack(data, sizeof(data), parts));
    data[13] = JRClipRTF;
    data[8] = 0xff;
    assert(!JRClipUnpack(data, sizeof(data), parts));
    static const uint8_t valid[] = "{\\rtf1 {nested}\\{\\}\\bin3 a\0b}\r\n";
    static const uint8_t bad[] = "{\\rtf1 \\bin16 a}";
    assert(JRClipRTFValid(valid, sizeof(valid)));
    assert(!JRClipRTFValid(bad, sizeof(bad)));
    uint8_t html[] = "Version:1.0\r\nStartHTML:0051\r\nEndHTML:0061\r\nX:1234\r\n<b>abc</b>";
    JRClipPart body;
    assert(JRClipHTMLBody(html, sizeof(html), &body));
    assert(body.size == 10 && !memcmp(body.bytes, "<b>abc</b>", 10));
    html[38] = '9';
    assert(!JRClipHTMLBody(html, sizeof(html), &body));
    assert(JRClipDecide(true, true) == JRClipConflict);
    assert(JRClipDecide(true, false) == JRClipSend);
    assert(JRClipDecide(false, true) == JRClipReceive);
    assert(JRClipDecide(false, false) == JRClipIdle);
    assert(!JRClipDelayMs(false, false, 2000));
    assert(JRClipDelayMs(true, false, 8000) > JRClipDelayMs(true, false, 40000));
    assert(JRClipDelayMs(false, true, 1000) == 6400);
    assert(JRClipDelayMs(true, true, 2000) > 6000);
    assert(JRClipDelayMs(true, false, 100000) == 180);
}

static void textChunks(void) {
    const size_t n = JRClipChunk * 73 + 275;
    uint8_t *data = calloc(n, 1), *copy = malloc(n), *hex = malloc(2*JRClipChunk);
    assert(data && copy && hex);
    data[0] = JRClipText;
    JRClipPutLE(data + 1, n - 9, 8);
    for (size_t i = 9; i < n - 2; i += 2) JRClipPutLE(data + i, 0x4e2d, 2);
    // A UTF-16 surrogate pair crosses an odd packet boundary after the header.
    JRClipPutLE(data + JRClipChunk - 3, 0xd83d, 2);
    JRClipPutLE(data + JRClipChunk - 1, 0xde00, 2);
    for (size_t pos = 0; pos < n; pos += JRClipChunk) {
        size_t count = n - pos < JRClipChunk ? n - pos : JRClipChunk;
        JRClipEncodeChunk(data + pos, count, hex);
        assert(JRClipDecodeChunk(hex, count * 2, copy + pos, n - pos));
        assert(!JRClipDecodeChunk(hex, count * 2 - 1, copy + pos, n - pos));
        hex[0] = 'G';
        assert(!JRClipDecodeChunk(hex, count * 2, copy + pos, n - pos));
    }
    JRClipPart parts[JRClipKinds];
    assert(!memcmp(data, copy, n) && JRClipUnpack(copy, n, parts));
    assert(parts[JRClipText].size == n - 9);
    copy[JRClipChunk] = 0;
    assert(!JRClipUnpack(copy, n, parts));
    free(data); free(copy); free(hex);
}

static void pictures(void) {
    uint8_t png[] = {
        137,80,78,71,13,10,26,10,0,0,0,13,73,72,68,82,0,0,0,1,0,0,0,1,8,4,0,0,0,181,28,12,2,
        0,0,0,11,73,68,65,84,120,218,99,100,248,15,0,1,5,1,1,39,24,227,102,
        0,0,0,0,73,69,78,68,174,66,96,130
    };
    assert(JRClipPNGValid(png, sizeof(png)));
    png[46] ^= 1;
    assert(!JRClipPNGValid(png, sizeof(png)));
    uint8_t bmp[48] = {40,0,0,0,1,0,0,0,2,0,0,0,1,0,24};
    bmp[40] = 255; bmp[46] = 255; // bottom blue, top red, padded rows
    JRClipBitmap image;
    uint8_t pixels[8];
    assert(JRClipReadBitmap(bmp, sizeof(bmp), false, &image));
    assert(JRClipPixels(&image, pixels, sizeof(pixels)));
    assert(pixels[0] == 255 && pixels[2] == 0 && pixels[6] == 255 && pixels[7] == 255);
    assert(!JRClipReadBitmap(bmp, sizeof(bmp)-1, false, &image));
    uint8_t v5[128] = {124,0,0,0,1,0,0,0,255,255,255,255,1,0,32,0,3};
    v5[42] = v5[45] = v5[48] = v5[55] = 255;
    v5[124] = 1; v5[125] = 2; v5[126] = 3; v5[127] = 128;
    assert(JRClipReadBitmap(v5, sizeof(v5), true, &image));
    assert(JRClipPixels(&image, pixels, 4));
    assert(pixels[0] == 3 && pixels[1] == 2 && pixels[2] == 1 && pixels[3] == 128);
    v5[112] = 1;
    assert(!JRClipReadBitmap(v5, sizeof(v5), true, &image));
    v5[112] = 0; v5[40] = 255;
    assert(!JRClipReadBitmap(v5, sizeof(v5), true, &image));
}

int main(void) {
    bundle();
    textChunks();
    pictures();
    puts("PASS iPad clipboard framing, 74 chunks, simultaneous edits, Unicode, HTML, RTF, PNG and DIB");
    return 0;
}
