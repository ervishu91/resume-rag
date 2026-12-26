"""Exercise a packaged server over HTTPS with synthetic input and an isolated fake Codex."""
import json
import os
import ssl
import subprocess
import tempfile
import time
from http.client import HTTPSConnection
from pathlib import Path

def fixture():
    # Single text page with byte offsets computed for the PDF cross-reference table.
    stream = b'BT /F1 12 Tf 60 700 Td (Alice Example Java) Tj ET'
    objects = [
        b'<< /Type /Catalog /Pages 2 0 R >>',
        b'<< /Type /Pages /Count 1 /Kids [3 0 R] >>',
        b'<< /Type /Page /Parent 2 0 R /MediaBox [0 0 612 792] /Resources << /Font << /F1 4 0 R >> >> /Contents 5 0 R >>',
        b'<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>',
        b'<< /Length %d >>\nstream\n'%len(stream)+stream+b'\nendstream',
    ]
    data = b'%PDF-1.4\n'
    offsets = []
    for i,obj in enumerate(objects,1):
        offsets.append(len(data))
        data += b'%d 0 obj\n'%i + obj + b'\nendobj\n'
    pos = len(data)
    data += b'xref\n0 6\n0000000000 65535 f \n'
    data += b''.join(b'%010d 00000 n \n'%offset for offset in offsets)
    return data + b'trailer\n<< /Root 1 0 R /Size 6 >>\nstartxref\n%d\n%%%%EOF\n'%pos

def check(home, port):
    tls = ssl.create_default_context(cafile=str(home/'localhost.pem'))
    auth = {'Authorization':'Bearer '+(home/'owner.token').read_text().strip()}
    def call(method, path, expected, headers=None, data=None):
        conn = HTTPSConnection('127.0.0.1',port,context=tls,timeout=30)
        try:
            conn.request(method,path,body=data,headers=headers or {})
            res = conn.getresponse()
            content = res.read()
            if res.status != expected:
                raise RuntimeError(f'{method} {path} expected {expected}, received {res.status}')
            return content
        finally:
            conn.close()
    call('GET','/',200)
    call('GET','/app.js',200)
    call('GET','/api/files',401,{'X-Resume-App':'1'})
    call('POST','/api/resumes',403,{**auth,'Origin':'https://other.invalid'})
    headers={**auth,'Content-Type':'multipart/form-data; boundary=FixtureBoundary'}
    data=(b'--FixtureBoundary\r\nContent-Disposition: form-data; name="file"; filename="test.pdf"\r\n'
          b'Content-Type: application/pdf\r\n\r\n'+fixture()+b'\r\n--FixtureBoundary--\r\n')
    uploaded=json.loads(call('POST','/api/resumes',200,headers,data))
    assert uploaded['profile']['name']=='Alice Example'
    assert json.loads(call('GET','/api/files',200,auth))==['test.pdf']
    assert json.loads(call('DELETE','/api/files?name=test.pdf',200,auth))==[]
    print('HTTPS, authentication, origin checks, PDF ingestion, listing and deletion passed.')

with tempfile.TemporaryDirectory() as temp:
    home=Path(temp).resolve()
    stub=home/'codex'
    stub.write_text("""#!/bin/sh
cat >/dev/null
while [ "$#" -gt 1 ]; do
  if [ "$1" = "-o" ]; then
    echo '{"skills":["Java"],"name":"Alice Example","phone":null,"email":null}' > "$2"
    exit 0
  fi
  shift
done
exit 1
""")
    stub.chmod(0o700)
    env={'PATH':str(home)+os.pathsep+os.environ['PATH'],'TMPDIR':str(home),'HOME':str(home),'RESUME_DATA_DIR':str(home)}
    with (home/'server.log').open('w') as log:
        app=subprocess.Popen(['java','-jar','target/resume-rag-1.0.0.jar','--server.port=0'],
                             env=env,stdout=log,stderr=log)
        try:
            for _ in range(300):
                output=(home/'server.log').read_text()
                if 'Tomcat started on port ' in output:
                    check(home,int(output.split('Tomcat started on port ')[1].split()[0]))
                    break
                if app.poll() is not None:
                    raise RuntimeError(output[-1400:])
                time.sleep(0.1)
            else:
                raise TimeoutError('Server startup timed out')
        finally:
            app.terminate()
            app.wait(timeout=30)
