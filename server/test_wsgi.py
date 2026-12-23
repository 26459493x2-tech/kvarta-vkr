import io,json,sys,tempfile,unittest
from pathlib import Path
from wsgiref.util import setup_testing_defaults
from wsgiref.validate import validator
sys.path.insert(0,str(Path(__file__).resolve().parents[1]))
from server import app,wsgi

class WsgiTests(unittest.TestCase):
    def setUp(self):
        self.tmp=tempfile.TemporaryDirectory();self.original_db=app.DB;app.DB=Path(self.tmp.name)/'wsgi.sqlite3';app.init_db(True);wsgi._auth_attempts.clear()
    def tearDown(self):app.DB=self.original_db;self.tmp.cleanup()
    def request(self,method,path,body=None,token='',content_type='application/json'):
        env={};setup_testing_defaults(env);env['REQUEST_METHOD']=method;env['PATH_INFO']=path;env['QUERY_STRING']='';env['REMOTE_ADDR']='127.0.0.1'
        raw=json.dumps(body).encode() if body is not None else b'';env['CONTENT_LENGTH']=str(len(raw));env['CONTENT_TYPE']=content_type;env['wsgi.input']=io.BytesIO(raw)
        if token:env['HTTP_AUTHORIZATION']='Bearer '+token
        response={}
        def start(status,headers,exc_info=None):response['status']=int(status.split()[0]);response['headers']=dict(headers)
        chunks=validator(wsgi.application)(env,start)
        try:response['body']=json.loads(b''.join(chunks))
        finally:
            if hasattr(chunks,'close'):chunks.close()
        return response
    def test_gateway_auth_and_private_routes(self):
        self.assertTrue(self.request('GET','/health')['body']['ok'])
        login=self.request('POST','/auth/login',{'email':'tenant@demo.local','password':'Demo2026!'});self.assertEqual(login['status'],200)
        token=login['body']['token'];self.assertEqual(self.request('GET','/requests',token=token)['status'],200)
        self.assertEqual(self.request('GET','/requests')['status'],401)
        self.assertEqual(self.request('GET','/me',token=token)['headers']['Cache-Control'],'no-store')
    def test_gateway_limits_and_content_type(self):
        self.assertEqual(self.request('POST','/auth/login',{},content_type='text/plain')['status'],415)
        self.assertEqual(self.request('DELETE','/listings/1')['status'],405)
        wsgi._auth_attempts.clear()
        for i in range(20):self.assertNotEqual(self.request('POST','/auth/login',{})['status'],429)
        response=self.request('POST','/auth/login',{});self.assertEqual(response['status'],429);self.assertEqual(response['headers']['Retry-After'],'60')

if __name__=='__main__':unittest.main(verbosity=2)
