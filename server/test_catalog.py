"""Import migration, repeatability and customer-visible API boundaries."""
import copy, json, sqlite3, sys, tempfile, threading, time, unittest
from pathlib import Path
from urllib.request import Request, urlopen
from urllib.error import HTTPError
sys.path.insert(0,str(Path(__file__).resolve().parents[1]))
from server import app
from server.import_catalog import import_catalog

def fixture():
    rows=[]
    for kind in ('apartment','room','house'):
        for period in ('month','day'):
            number=len(rows)+1000
            rows.append({'source_name':'Move.ru','source_url':'https://nn.move.ru/objects/test_'+str(number)+'/',
                'title':'Тестовый объект '+str(number),'city':'Нижний Новгород','address':'Тестовая улица, '+str(number),
                'price':25000 if period=='month' else 2000,'rooms':1,'area':35.5,
                'property_type':kind,'rent_period':period,'floor_label':'2/5 эт.'})
    return {'schema':1,'one_time_snapshot':True,'observed_at':int(time.time()),'items':rows}

class CatalogTests(unittest.TestCase):
    def setUp(self):
        self.tmp=tempfile.TemporaryDirectory();self.original_db=app.DB;app.DB=Path(self.tmp.name)/'catalog.sqlite3';app.init_db(True)
        self.server=app.ThreadingHTTPServer(('127.0.0.1',0),app.Handler)
        self.thread=threading.Thread(target=self.server.serve_forever,daemon=True);self.thread.start()
        self.base='http://127.0.0.1:'+str(self.server.server_address[1])
        self.token=self.api('POST','/auth/login',{'email':'tenant@demo.local','password':'Demo2026!'})[1]['token']
    def tearDown(self):
        self.server.shutdown();self.server.server_close();self.thread.join();app.DB=self.original_db;self.tmp.cleanup()
    def api(self,method,path,body=None,token=''):
        headers={'Content-Type':'application/json'}
        if token:headers['Authorization']='Bearer '+token
        request=Request(self.base+path,data=None if body is None else json.dumps(body).encode(),headers=headers,method=method)
        try:
            with urlopen(request,timeout=5) as response:return response.status,json.load(response)
        except HTTPError as error:return error.code,json.load(error)
    def test_import_repeat_preserves_favorites_and_updates_same_id(self):
        data=fixture();self.assertEqual(import_catalog(data)['inserted'],6)
        first=self.api('GET','/listings?rent_period=all')[1]['items'][0];ident=first['id']
        self.assertEqual(self.api('POST',f'/favorites/{ident}',{},self.token)[0],200)
        self.assertEqual(import_catalog(data)['unchanged'],6)
        for row in data['items']:row['price']+=100
        self.assertEqual(import_catalog(data)['updated'],6)
        saved=self.api('GET','/listings?favorite=1&rent_period=all',token=self.token)[1]['items']
        self.assertEqual(len(saved),1);self.assertEqual(saved[0]['id'],ident);self.assertEqual(saved[0]['price'],first['price']+100)
        self.assertTrue(saved[0]['external']);self.assertFalse(saved[0]['can_apply'])
    def test_month_day_and_property_filters_are_separate(self):
        import_catalog(fixture())
        legacy=self.api('GET','/listings')[1]['items'];self.assertTrue(all(row['rent_period']=='month' for row in legacy))
        self.assertEqual(self.api('GET','/listings?rent_period=all')[1]['total'],12)
        for kind in ('apartment','room','house'):
            rows=self.api('GET',f'/listings?rent_period=day&property_type={kind}')[1]['items']
            self.assertEqual(len(rows),1);self.assertEqual(rows[0]['property_type'],kind);self.assertEqual(rows[0]['rent_period'],'day')
        self.assertEqual(self.api('GET','/listings?rent_period=year')[0],400)
        self.assertEqual(self.api('GET','/listings?property_type=office')[0],400)
        studios=self.api('GET','/listings?rooms=0&rent_period=all')[1]['items']
        self.assertTrue(all(row['property_type']=='apartment' and row['rooms']==0 for row in studios))
        self.assertEqual(self.api('GET','/catalog-info')[1]['external_listings'],6)
    def test_external_listing_cannot_receive_an_undeliverable_request(self):
        import_catalog(fixture());ident=self.api('GET','/listings?rent_period=day')[1]['items'][0]['id']
        status,error=self.api('POST','/requests',{'listing_id':ident,'note':'Хочу арендовать'},self.token)
        self.assertEqual(status,409);self.assertIn('источника',error['error'])
        self.assertEqual(self.api('GET','/requests',token=self.token)[1]['items'],[])
        self.assertEqual(self.api('POST','/requests',{'listing_id':1,'note':'Хочу посмотреть'},self.token)[0],200)
        self.assertEqual(self.api('POST','/auth/register',{'name':'Тест','email':'move@catalog.klyuch.invalid','password':'Strongpass2026!','role':'landlord'})[0],400)
    def test_untrusted_or_invalid_import_is_rejected_before_writing(self):
        for field,value in [('source_url','https://attacker.example/object/1000'),('property_type','office'),('rent_period','hour'),('city','Другой город')]:
            data=fixture();data['items'][-1][field]=value
            with self.assertRaises((AssertionError,app.ApiError)):import_catalog(data)
        self.assertEqual(self.api('GET','/catalog-info')[1]['external_listings'],0)
    def test_existing_database_migration_is_additive_and_repeatable(self):
        app.DB=Path(self.tmp.name)/'old.sqlite3'
        with sqlite3.connect(app.DB) as conn:
            conn.executescript("""CREATE TABLE users(id INTEGER PRIMARY KEY,name TEXT NOT NULL,email TEXT NOT NULL UNIQUE,password TEXT NOT NULL,role TEXT NOT NULL);
                CREATE TABLE listings(id INTEGER PRIMARY KEY,owner_id INTEGER NOT NULL REFERENCES users(id),title TEXT NOT NULL,city TEXT NOT NULL,address TEXT NOT NULL,price INTEGER NOT NULL,rooms INTEGER NOT NULL,area REAL NOT NULL,description TEXT NOT NULL,photo TEXT NOT NULL DEFAULT '',image_key INTEGER NOT NULL DEFAULT 0,published INTEGER NOT NULL DEFAULT 1,created_at INTEGER NOT NULL);
                INSERT INTO users VALUES(42,'Существующий автор','existing@example.invalid','unrelated hash','landlord');
                INSERT INTO listings VALUES(77,42,'Существующее объявление','Нижний Новгород','Прежний адрес, 1',30000,2,45,'Прежнее описание','',0,1,1700000000);""")
        conn.close()
        app.init_db(False);app.init_db(False)
        with app.db() as conn:
            listing=conn.execute('SELECT * FROM listings WHERE id=77').fetchone()
            self.assertEqual(listing['owner_id'],42);self.assertEqual(listing['description'],'Прежнее описание')
            self.assertEqual(listing['source_url'],'');self.assertEqual(listing['rent_period'],'month')

if __name__=='__main__':unittest.main(verbosity=2)
