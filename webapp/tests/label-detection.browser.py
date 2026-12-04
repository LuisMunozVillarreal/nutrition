"""Run with Python Playwright and CHROME_BIN (default: google-chrome)."""
import os
import shutil
import subprocess
from functools import partial
from http.server import SimpleHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from tempfile import TemporaryDirectory
from threading import Thread

from playwright.sync_api import sync_playwright

ROOT = Path(__file__).resolve().parents[1]


def test_live_label_detection():
    with TemporaryDirectory() as tmp, sync_playwright() as pw:
        subprocess.run(['npm', 'run', 'label-ocr:assets'], cwd=ROOT, check=True)
        site = Path(tmp)
        (site / 'label-ocr').symlink_to(ROOT / 'public/label-ocr')
        subprocess.run([ROOT / 'node_modules/.bin/esbuild', 'src/lib/labelDetection.ts',
                        '--bundle', '--format=esm', f'--outfile={site}/detector.js'],
                       cwd=ROOT, check=True)
        (site / 'index.html').write_text('<video muted playsinline></video>')
        server = ThreadingHTTPServer(('127.0.0.1', 0), partial(SimpleHTTPRequestHandler, directory=tmp))
        Thread(target=server.serve_forever, daemon=True).start()
        try:
            origin = f'http://127.0.0.1:{server.server_port}'
            browser = pw.chromium.launch(executable_path=os.getenv('CHROME_BIN') or shutil.which('google-chrome') or shutil.which('chromium'))
            page = browser.new_page()
            # Restrict workers as well as the document: only same-origin GETs.
            requests = []
            def route(request):
                req = request.request
                requests.append((req.method, req.url))
                if req.url.startswith(origin + '/') and req.method == 'GET':
                    request.continue_()
                else:
                    request.abort()
            page.context.route('**/*', route)
            page.goto(origin)
            page.evaluate("""async () => {
                const {startLabelDetection} = await import('/detector.js');
                const canvas = document.createElement('canvas');
                canvas.width = 640; canvas.height = 400;
                const ctx = canvas.getContext('2d');
                window.paint = lines => {
                    ctx.fillStyle = 'white'; ctx.fillRect(0, 0, 640, 400);
                    ctx.fillStyle = 'black'; ctx.font = 'bold 32px sans-serif';
                    lines.forEach((line, i) => ctx.fillText(line, 24, 50 + i * 54));
                };
                paint(['Nutrition Facts', 'Serving Size 100 g', 'Calories 250', 'Total Fat 8 g', 'Protein 12 g']);
                const video = document.querySelector('video');
                video.srcObject = canvas.captureStream(5); await video.play();
                window.results = [];
                window.stopOCR = startLabelDetection(video, value => results.push(value));
            }""")
            page.wait_for_function('results.includes(true)')
            page.evaluate("paint(['PROTEIN', 'Protein Bar', 'Made in small batches', 'Store in a cool place'])")
            page.wait_for_function('results.at(-1) === false')
            page.evaluate("paint(['Serving Size 100 g', 'Calories 250', 'Total Fat 8 g'])")
            page.wait_for_function('results.at(-1) === true')
            page.evaluate('stopOCR()')
            assert all(method == 'GET' and url.startswith(origin + '/') for method, url in requests)
            browser.close()
        finally:
            server.shutdown()
            server.server_close()


if __name__ == '__main__':
    test_live_label_detection()
