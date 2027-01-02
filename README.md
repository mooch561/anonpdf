# AnonPDF 中文 த

An update over the original [AnonPDF](https://github.com/FanFeast/anonpdf) that translates Chinese PDFs into English, and English or Hindi PDFs into Tamil, on Android.

For everything else the app does, see the [original README](https://github.com/FanFeast/anonpdf#readme).

## Now with Tamil support (தமிழ்)

| From | To | Notes |
|---|---|---|
| Chinese | English | |
| English | Tamil | |
| Hindi | Tamil | Translated through English |

## Translate

![The Translate button under Content in the editor](docs/translate-button.jpg)

1. Open a PDF and tap the pencil icon to edit it.
2. Under **Content**, tap **Translate**.
3. Enter a page range if needed, choose **Chinese → English**, **English → Tamil** or **Hindi → Tamil**, then choose where to save.

## Good to know

- Translation happens on the phone. The app still has no internet permission.
- Pending edits are included.
- The saved PDF is made of page images, so its text cannot be selected or searched.
- Machine translation and text recognition make mistakes. Check amounts and terms against the original.
- The desktop versions are unchanged.

## Building

    ./gradlew exportApk

The first build needs internet to download the translation models and the Chinese, English and Hindi OCR packs, which are packed into the APK.

## Credits

- [IndicTrans2](https://github.com/AI4Bharat/IndicTrans2) by AI4Bharat (MIT), in the ONNX versions by hari31416 ([English to Tamil](https://huggingface.co/hari31416/indictrans2-en-indic-dist-200M-ONNX-int8), [Hindi to English](https://huggingface.co/hari31416/indictrans2-indic-en-dist-200M-ONNX-int8))
- [AnonPDF](https://github.com/FanFeast/anonpdf) by FanFeast (see [LICENSE](LICENSE))
- [OPUS-MT zh-en](https://huggingface.co/Helsinki-NLP/opus-mt-zh-en) by Helsinki-NLP (CC BY 4.0), in the [ONNX version by Xenova](https://huggingface.co/Xenova/opus-mt-zh-en)
- [Tesseract Chinese, English and Hindi data](https://github.com/tesseract-ocr/tessdata_best) (Apache 2.0)
