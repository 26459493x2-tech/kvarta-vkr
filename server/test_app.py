"""Integration checks against a real HTTP server and a disposable SQLite database."""
import importlib.util, json, tempfile, threading, unittest
from pathlib import Path
from urllib.request import Request, urlopen
from urllib.error import HTTPError

spec=importlib.util.spec_from_file_location('klyuch_server',Path(__file__).with_name('app.py'))
app=importlib.util.module_from_spec(spec);spec.loader.exec_module(app)

class WorkflowTests(unittest.TestCase):
    def setUp(self):
        self.tmp=tempfile.TemporaryDirectory();app.DB=Path(self.tmp.name)/'test.sqlite3';app.init_db(True)
        self.server=app.ThreadingHTTPServer(('127.0.0.1',0),app.Handler)
        self.thread=threading.Thread(target=self.server.serve_forever,daemon=True);self.thread.start()
        self.base='http://127.0.0.1:'+str(self.server.server_address[1])
        self.owner=self.login('owner@demo.local');self.tenant=self.login('tenant@demo.local')
    def tearDown(self):
        self.server.shutdown();self.server.server_close();self.thread.join();self.tmp.cleanup()
    def api(self,method,path,body=None,token=''):
        headers={'Content-Type':'application/json'}
        if token:headers['Authorization']='Bearer '+token
        req=Request(self.base+path,data=None if body is None else json.dumps(body).encode(),headers=headers,method=method)
        try:
            with urlopen(req,timeout=5) as r:return r.status,json.load(r)
        except HTTPError as e:return e.code,json.load(e)
    def login(self,email):
        status,data=self.api('POST','/auth/login',{'email':email,'password':'Demo2026!'})
        self.assertEqual(status,200,data);return data['token']
    def third(self,role='tenant'):
        status,data=self.api('POST','/auth/register',{'name':'Третий пользователь','email':role+'3@test.local','password':'Strongpass2026!','role':role})
        self.assertEqual(status,200,data);return data['token']
    def create_request(self):
        code,data=self.api('POST','/requests',{'listing_id':1,'note':'Добрый день! Хочу посмотреть квартиру.'},self.tenant)
        self.assertEqual(code,200,data);return data['request']['id']
    def test_registration_login_and_token_revocation(self):
        token=self.third();status,data=self.api('GET','/me',token=token);self.assertEqual(status,200);self.assertNotIn('password',data['user'])
        self.assertEqual(self.api('POST','/auth/register',{'name':'Еще один','email':'tenant3@test.local','password':'Strongpass2026!','role':'tenant'})[0],409)
        self.assertEqual(self.api('POST','/auth/login',{'email':'tenant3@test.local','password':'Wrongpass!'})[0],401)
        self.assertEqual(self.api('POST','/auth/logout',{},token)[0],200)
        self.assertEqual(self.api('GET','/me',token=token)[0],401)
    def test_russian_search_filters_and_persistence(self):
        from urllib.parse import quote
        status,data=self.api('GET','/listings?q='+quote('СВЕТЛАЯ'))
        self.assertEqual(status,200);self.assertEqual(len(data['items']),1)
        status,data=self.api('GET','/listings?max_price=30000&rooms=0');self.assertEqual(len(data['items']),1)
        self.assertEqual(self.api('POST','/favorites/1',{},self.tenant)[1]['favorite'],True)
        self.assertEqual(self.api('GET','/listings?favorite=1',token=self.owner)[1]['items'],[])
        self.assertEqual(len(self.api('GET','/listings?favorite=1',token=self.login('tenant@demo.local'))[1]['items']),1)
        self.assertEqual(self.api('POST','/favorites/1',{},self.tenant)[1]['favorite'],False)
    def test_listing_ownership_and_publication(self):
        third=self.third('landlord')
        self.assertEqual(self.api('PATCH','/listings/1',{'title':'Чужой объект'},third)[0],404)
        self.assertEqual(self.api('POST','/listings',{},self.tenant)[0],403)
        body={'title':'Новая квартира','city':'Тестовый город','address':'Тестовая улица, 12','price':40000,'rooms':2,'area':50,'description':'Полное тестовое описание квартиры.','photo':''}
        status,data=self.api('POST','/listings',body,third);self.assertEqual(status,200,data);ident=data['listing']['id']
        self.assertEqual(self.api('PATCH','/listings/'+str(ident),{'published':False},third)[0],200)
        self.assertEqual(self.api('GET','/listings/'+str(ident))[0],404)
        self.assertEqual(len(self.api('GET','/listings?mine=1',token=third)[1]['items']),1)
        self.assertEqual(self.api('POST','/requests',{'listing_id':ident,'note':'Хочу арендовать'},self.tenant)[0],404)
    def test_request_lifecycle_and_message_idempotency(self):
        rid=self.create_request();other=self.third()
        self.assertEqual(self.api('GET',f'/requests/{rid}/messages',token=other)[0],404)
        self.assertEqual(self.api('GET','/requests',token=other)[1]['items'],[])
        self.assertEqual(self.api('POST','/requests',{'listing_id':1,'note':'Еще одна заявка'},self.tenant)[0],409)
        self.assertEqual(self.api('PATCH',f'/requests/{rid}',{'status':'accepted'},self.tenant)[0],409)
        self.assertEqual(self.api('PATCH',f'/requests/{rid}',{'status':'accepted'},self.owner)[0],200)
        body={'body':'Приходите завтра в 18:00','client_id':'test-message-01'}
        a=self.api('POST',f'/requests/{rid}/messages',body,self.owner);b=self.api('POST',f'/requests/{rid}/messages',body,self.owner)
        self.assertEqual(a[0],200);self.assertEqual(len(a[1]['items']),2);self.assertEqual(len(b[1]['items']),2)
        self.assertEqual(self.api('POST',f'/requests/{rid}/messages',{'body':'Другой текст','client_id':'test-message-01'},self.owner)[0],409)
        self.assertEqual(self.api('PATCH',f'/requests/{rid}',{'status':'completed'},self.owner)[0],200)
        self.assertEqual(self.api('POST',f'/requests/{rid}/messages',{'body':'Позднее сообщение','client_id':'test-message-02'},self.tenant)[0],409)
        self.assertEqual(self.api('GET',f'/requests/{rid}/messages',token=self.tenant)[0],200)
        self.assertEqual(self.api('PATCH',f'/requests/{rid}',{'status':'pending'},self.owner)[0],409)
    def test_cancellation_and_authentication_boundaries(self):
        rid=self.create_request()
        self.assertEqual(self.api('GET','/requests')[0],401)
        self.assertEqual(self.api('POST','/favorites/1',{})[0],401)
        self.assertEqual(self.api('PATCH',f'/requests/{rid}',{'status':'cancelled'},self.tenant)[0],200)
        self.assertEqual(self.api('PATCH',f'/requests/{rid}',{'status':'accepted'},self.owner)[0],409)
        self.assertIsInstance(self.create_request(),int)
    def test_input_validation(self):
        self.assertEqual(self.api('GET','/listings?rooms=abc')[0],400)
        self.assertEqual(self.api('GET','/listings?max_price=-1')[0],400)
        self.assertEqual(self.api('POST','/auth/register',{'name':'Тест','email':'badmail','password':'Strongpass2026!','role':'tenant'})[0],400)
        self.assertEqual(self.api('POST','/auth/register',{'name':'Тест','email':'test@test.local','password':'Strongpass2026!','role':'admin'})[0],400)
        self.assertEqual(self.api('PATCH','/listings/1',{'photo':'not a photo'},self.owner)[0],400)
        self.assertEqual(self.api('PATCH','/listings/1',{'price':-1},self.owner)[0],400)
    def test_pagination_does_not_hide_matching_objects(self):
        body={'title':'Проверка страниц','city':'Тест','address':'Тестовая улица, 12','price':40000,'rooms':2,'area':50,'description':'Тестовое описание квартиры.','photo':''}
        for i in range(13):self.assertEqual(self.api('POST','/listings',body,self.owner)[0],200)
        from urllib.parse import quote
        path='/listings?q='+quote('Проверка страниц')
        first=self.api('GET',path)[1];second=self.api('GET',path+'&offset=12')[1]
        self.assertEqual(first['total'],13);self.assertEqual(len(first['items']),12);self.assertTrue(first['has_more'])
        self.assertEqual(len(second['items']),1);self.assertFalse(second['has_more'])
        self.assertFalse(set(x['id'] for x in first['items'])&set(x['id'] for x in second['items']))
        self.assertEqual(self.api('GET','/listings?offset=-1')[0],400)

if __name__=='__main__':unittest.main(verbosity=2)
