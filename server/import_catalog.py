"""Import reviewed factual listing metadata without impersonating advertisers."""
from collections import Counter
from datetime import datetime, timezone
from pathlib import Path
from urllib.parse import urlsplit
import argparse, json, re, secrets
from . import app

PROVIDERS = {'nn.move.ru': ('Move.ru', 'move'), 'www.gipernn.ru': ('GIPERNN', 'gipernn'),
             'nn.sutochno.ru': ('Суточно.ру', 'sutochno')}
FIELDS = ('title','city','address','price','rooms','area','description','photo','property_type','rent_period',
          'source_name','observed_at','source_updated_at','floor_label','price_note')

def validate_catalog(payload):
    assert payload.get('schema') == 1 and payload.get('one_time_snapshot') is True, 'Unsupported import'
    observed = payload['observed_at']
    assert isinstance(observed, int) and 1_700_000_000 < observed <= int(__import__('time').time()) + 300
    rows = payload['items']
    assert 0 < len(rows) <= 20000, 'Unexpected import size'
    urls = set(); checked = []
    for source in rows:
        value = dict(source)
        uri = urlsplit(value['source_url'])
        assert uri.scheme == 'https' and uri.hostname in PROVIDERS and uri.netloc == uri.hostname
        assert not uri.query and not uri.fragment and not uri.username
        assert value['source_url'] not in urls, 'Duplicate URL'
        urls.add(value['source_url'])
        name, provider = PROVIDERS[uri.hostname]
        assert value['source_name'] == name
        if provider == 'move':assert re.fullmatch(r'/objects/[a-zA-Z0-9_-]+/?', uri.path)
        if provider == 'gipernn':assert re.fullmatch(r'/arenda-(?:kvartir(?:-na-sutki)?|komnat|domov)/[a-zA-Z0-9_-]+', uri.path)
        if provider == 'sutochno':assert re.fullmatch(r'/[0-9]+/?', uri.path)
        assert value['city'] == 'Нижний Новгород'
        value['description'] = ('Объявление аренды из открытого каталога ' + name + '. Разовый сбор ' +
            datetime.fromtimestamp(observed, timezone.utc).strftime('%d.%m.%Y') +
            '. Фотографии, описание, контакты и полные условия доступны в оригинале. '
            'Цена и доступность могли измениться; уточните их у автора на сайте источника.')
        value['photo'] = ''; value['observed_at'] = observed
        for field in ('source_updated_at','floor_label','price_note'):
            value.setdefault(field, '')
            assert isinstance(value[field], str) and len(value[field]) <= 200
        app.listing_fields(value)
        checked.append(value)
    return checked

def import_catalog(payload):
    rows = validate_catalog(payload)
    app.init_db(False)
    totals = Counter(); providers = Counter()
    with app.db() as conn:
        conn.execute('BEGIN IMMEDIATE')
        owners = {}
        for host, (name, provider) in PROVIDERS.items():
            if not any(row['source_name'] == name for row in rows):continue
            email = provider + '@catalog.klyuch.invalid'
            label = 'Внешний каталог: ' + name
            existing = conn.execute('SELECT * FROM users WHERE email=?', (email,)).fetchone()
            if existing:
                assert existing['name'] == label and existing['role'] == 'landlord', 'Reserved account conflict'
                owners[name] = existing['id']
            else:
                owners[name] = conn.execute('INSERT INTO users(name,email,password,role) VALUES(?,?,?,?)',
                    (label, email, app.password_hash(secrets.token_urlsafe(48)), 'landlord')).lastrowid
        for row in rows:
            old = conn.execute('SELECT * FROM listings WHERE source_url=?', (row['source_url'],)).fetchone()
            values = [row[field] for field in FIELDS]
            if old:
                assert old['owner_id'] == owners[row['source_name']], 'Import ownership conflict'
                if all(old[field] == row[field] for field in FIELDS) and old['published']:
                    totals['unchanged'] += 1
                else:
                    conn.execute('UPDATE listings SET '+','.join(field+'=?' for field in FIELDS)+',published=1 WHERE id=?', [*values,old['id']])
                    totals['updated'] += 1
            else:
                fields = ['owner_id','source_url','created_at', *FIELDS]
                conn.execute('INSERT INTO listings('+','.join(fields)+') VALUES('+','.join('?' for _ in fields)+')',
                             [owners[row['source_name']], row['source_url'], row['observed_at'], *values])
                totals['inserted'] += 1
            providers[row['source_name']] += 1
    return {'status': 'PASS', **{key:totals[key] for key in ('inserted','updated','unchanged')},
            'total_in_snapshot': len(rows), 'providers': dict(providers), 'observed_at':payload['observed_at']}

if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    parser.add_argument('catalog', type=Path)
    parser.add_argument('--db', type=Path, required=True)
    args = parser.parse_args(); app.DB = args.db
    print(json.dumps(import_catalog(json.loads(args.catalog.read_text(encoding='utf8'))),ensure_ascii=False))
