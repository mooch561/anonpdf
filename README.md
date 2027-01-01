# AnonPDF 中文

An update over the original [AnonPDF](https://github.com/FanFeast/anonpdf) that translates Chinese PDFs into English on Android.

For everything else the app does, see the [original README](https://github.com/FanFeast/anonpdf#readme).

## Translate (Chinese → English)

![The Translate button under Content in the editor](docs/translate-button.jpg)

1. Open a PDF and tap the pencil icon to edit it.
2. Under **Content**, tap **Translate**.
3. Wait while the pages are translated, then choose where to save the English PDF.

## Good to know

- Translation happens on the phone. The app still has no internet permission.
- All pages are translated, including any pending edits.
- The saved PDF is made of page images, so its text cannot be selected or searched.
- Machine translation and text recognition make mistakes. Check amounts and terms against the original.
- The desktop versions are unchanged.

## Building

    ./gradlew exportApk

The first build needs internet to download the translation model and the Chinese OCR pack, which are packed into the APK.

## Credits

- [AnonPDF](https://github.com/FanFeast/anonpdf) by FanFeast (see [LICENSE](LICENSE))
- [OPUS-MT zh-en](https://huggingface.co/Helsinki-NLP/opus-mt-zh-en) by Helsinki-NLP (CC BY 4.0), in the [ONNX version by Xenova](https://huggingface.co/Xenova/opus-mt-zh-en)
- [Tesseract Chinese data](https://github.com/tesseract-ocr/tessdata_best) (Apache 2.0)
