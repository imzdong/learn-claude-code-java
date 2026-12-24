---
name: pdf
description: Extract text and summarize PDF files
---

# PDF Handling

When this skill is loaded, follow these steps:

1. Locate the PDF file with `glob`.
2. Use `bash` with `pdftotext` (if available) or a Python PDF library to extract text.
3. Summarize the extracted text concisely, preserving headings and key numbers.
4. If extraction fails, report the exact error instead of guessing the content.
