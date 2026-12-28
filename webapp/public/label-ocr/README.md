`eng.traineddata` is the English integer model from `tesseract-ocr/tessdata_fast`, tag `4.1.0` (Apache-2.0; see LICENSE-model). SHA-256: `7d4322bd2a7749724879683fc3912cb542f19906c83bcc1a52132556427170b2`.

`npm run dev` and `npm run build` copy the pinned tesseract-wasm runtime from node_modules. The worker fetches one WASM variant and the model from this directory, not a CDN.
