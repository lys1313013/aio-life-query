#!/usr/bin/env python3
"""Release gate: real runtime images, fictitious users, isolated PostgreSQL/Redis."""
from decimal import Decimal
import json
import re
import subprocess

from runtime_test_stack import DATASETS, ROOT, RuntimeStack, docker, request

USER_A = '8000000000000000001'
USER_B = '8000000000000000002'


def literal(value):
    if value is None:
        return 'NULL'
    if isinstance(value, int):
        return str(value)
    return "'" + str(value).replace("'", "''") + "'"


def fixture():
    lines = []
    for dataset in DATASETS:
        if dataset.get('nativeSql'):
            continue
        columns = [field['column'] + ' ' + field['sqlType'] + (' NOT NULL' if not field['nullable'] else '')
                   for field in dataset['fields'].values()]
        lines.append('CREATE TABLE ' + dataset['name'] + '(' + ','.join(columns) + ', PRIMARY KEY(id));')
        for index, (owner, deleted) in enumerate([(101, 0), (101, 0), (102, 0), (101, 1)]):
            values = []
            for name, field in dataset['fields'].items():
                kind = field['kind']
                value = 'fixture'
                if kind == 'ID': value = 21
                elif kind == 'INT': value = 26 if index == 0 else 14 if owner == 101 else 1000
                elif kind == 'DECIMAL': value = '19.99' if index == 0 else '20.02' if owner == 101 else '999999.00'
                elif kind == 'DATE': value = '2026-10-01'
                elif kind == 'DATETIME': value = '2026-10-01 10:00:00'
                elif kind == 'STATUS': value = 'completed'
                elif kind == 'JSON': value = '{"fixture":true,"pages":[1,2]}'
                if name == 'id': value = 9007199254740993 + index
                elif name == 'userId': value = owner
                elif name in ['createUser', 'updateUser']: value = 999
                elif name == 'isDeleted': value = deleted
                elif name == 'categoryId': value = 1
                elif name == 'exerciseTypeId': value = 21
                elif name == 'startMinute': value = 0
                elif name == 'endMinute': value = 59
                elif name == 'durationMinutes': value = 60
                values.append(literal(value))
            lines.append('INSERT INTO ' + dataset['name'] + '(' + ','.join(f['column'] for f in dataset['fields'].values())
                         + ') VALUES (' + ','.join(values) + ');')
    lines += [
        """
ALTER TABLE movie ADD COLUMN platform VARCHAR(32), ADD COLUMN external_key VARCHAR(128);
CREATE TABLE ranking_list(id BIGINT PRIMARY KEY, publisher_code VARCHAR(32), list_key VARCHAR(64), edition_key VARCHAR(64), is_deleted SMALLINT);
CREATE TABLE ranking_list_item(ranking_list_id BIGINT, creative_work_id BIGINT, rank INTEGER, is_deleted SMALLINT);
CREATE TABLE creative_work(id BIGINT PRIMARY KEY, platform VARCHAR(32), resource_type VARCHAR(32), external_key VARCHAR(128), title VARCHAR(255), is_deleted SMALLINT);
INSERT INTO ranking_list VALUES (1,'douban','movie_top250','current',0),(2,'douban','movie_top250','prior',0),
 (3,'douban','movie_awards','current',0),(4,'journal','movie_top250','current',0),
 (5,'douban','movie_awards','retired',1);
INSERT INTO creative_work VALUES
 (30001,'douban','movie_subject','30001','Film A',0),(30002,'douban','movie_subject','30002','Film B',0),
 (30003,'douban','movie_subject','30003','Film C',0),(30004,'douban','movie_subject','30004','Film D',0),
 (30005,'douban','movie_subject','30005','Film E',1),(30006,'douban','movie_subject','30006','Film F',0),
 (30007,'other','movie_subject','30007','Film G',0);
INSERT INTO ranking_list_item VALUES (1,30001,1,0),(1,30002,2,0),(1,30003,3,0),
 (1,30004,4,1),(1,30005,5,0),(2,30006,6,0),(1,30007,7,0),
 (3,30001,1,0),(3,30006,2,0),(4,30006,1,0),(5,30001,1,0);
UPDATE movie SET platform='douban', external_key=CASE WHEN user_id=101 AND is_deleted=0 THEN '30001' ELSE '30002' END;
UPDATE movie SET finish_date=NULL WHERE user_id=101 AND is_deleted=0;
INSERT INTO movie(id,title,type,user_id,is_deleted,create_time,update_time,platform,external_key,status) VALUES
 (30101,'Unfinished',1,101,0,'2012-01-01','2012-01-01','douban','30003','in_progress'),
 (30102,'Dropped from ranking',1,101,0,'2012-01-01','2012-01-01','douban','30004','completed'),
 (30103,'Deleted work',1,101,0,'2012-01-01','2012-01-01','douban','30005','completed'),
 (30104,'Prior edition',1,101,0,'2012-01-01','2012-01-01','douban','30006','completed'),
 (30105,'Other provider',1,101,0,'2012-01-01','2012-01-01','other','30002','completed'),
 (30106,'Unsupported work source',1,101,0,'2012-01-01','2012-01-01','other','30007','completed');
""",
        'CREATE TABLE time_tracker_category(id BIGINT PRIMARY KEY,user_id BIGINT,template_id BIGINT,name VARCHAR(100),is_deleted SMALLINT);',
        "INSERT INTO time_tracker_category VALUES(1,NULL,NULL,'公共分类',0),(2,101,1,'休息',0),(3,102,1,'学习',0);",
        'CREATE TABLE user_dict_data(id BIGINT PRIMARY KEY,user_id BIGINT,template_id BIGINT,dict_type VARCHAR(80),dict_label VARCHAR(100),is_readonly SMALLINT,is_deleted SMALLINT);',
        "INSERT INTO user_dict_data VALUES(21,NULL,NULL,'exercise_type','公共运动',0,0),(22,NULL,NULL,'income_type','公共收入',0,0),(31,101,21,'exercise_type','俯卧撑',0,0),(32,102,21,'exercise_type','慢跑',0,0),(33,101,22,'income_type','工资',0,0),(34,102,22,'income_type','稿费',0,0);",
        'CREATE TABLE income(user_id BIGINT,income_type_id BIGINT,income_date DATE,gross_amount NUMERIC(18,2),is_deleted SMALLINT);',
        "INSERT INTO income VALUES(101,22,'2026-10-01',19.99,0),(101,22,'2026-10-02',20.02,0),(102,22,'2026-10-01',999999.00,0),(101,22,'2026-10-03',888888.00,1);",
        'CREATE TABLE sys_user(id BIGINT PRIMARY KEY,password TEXT);',
        "INSERT INTO sys_user VALUES(101,'must-not-be-readable');",
        (ROOT / 'deploy/readonly-account.sql.example').read_text().replace('aio_query_read', 'fixture_read').replace('REPLACE_WITH_RANDOM_PASSWORD', 'fixture-read'),
    ]
    return re.sub(r'\b(101|102)\b', lambda match: USER_A if match[0] == '101' else USER_B, '\n'.join(lines))


def where(dataset):
    if not dataset['rangeFields']:
        return 'rankingListKey:{_eq:"movie_top250"}'
    return dataset['rangeFields'][0] + ':{_gte:"2026-10-01",_lt:"2026-11-01"}'


def check_rows(stack):
    for dataset in DATASETS:
        stack.reset_rates()
        selections = ' '.join(dataset['fields'])
        graphql = '{' + dataset['root'] + '(where:{' + where(dataset) + '}){' + selections + '}}'
        rows = stack.query({'query': graphql})[dataset['root']]
        other = stack.query({'query': graphql}, 'user-b')[dataset['root']]
        expected = 1 if dataset.get('nativeSql') else 2
        if dataset['name'] == 'b_video':
            assert rows[0]['pagesInfo'] == {'fixture': True, 'pages': [1, 2]}
            assert rows[0]['createdAt'] == '2026-10-01T10:00:00'
        if dataset['name'] == 'income_month':
            assert rows[0]['id'] == USER_A + ':22:2026-10-01'
            assert rows[0]['monthlyAmount'] == '40.01'
        assert len(rows) == expected and len(other) == 1, (dataset['name'], rows, other)
        assert all(row['userId'] == USER_A and row['isDeleted'] == 0 for row in rows)
        assert all(row['userId'] == USER_B for row in other)
        if not dataset.get('nativeSql'):
            assert rows[0]['id'] in ['9007199254740993', '9007199254740994']
        if dataset['name'] == 'movie_ranking':
            assert [row['id'] for row in rows] == ['30001'] and [row['id'] for row in other] == ['30002']
        stats = '{' + dataset['statsRoot'] + '(where:{' + where(dataset) + '}){count}}'
        assert stack.query({'query': stats})[dataset['statsRoot']]['count'] == str(expected)
        for additional in ['userId:{_eq:"' + USER_B + '"}', 'isDeleted:{_eq:1}']:
            def narrow(document):
                return document.replace('where:{', 'where:{' + additional + ',')
            assert stack.query({'query': narrow(graphql)})[dataset['root']] == []
            assert stack.query({'query': narrow(stats)})[dataset['statsRoot']]['count'] == '0'
        empty = (stats.replace('2026-10-01', '2099-10-01').replace('2026-11-01', '2099-11-01')
                 if dataset['rangeFields'] else stats.replace('movie_top250', 'missing_ranking'))
        assert stack.query({'query': empty})[dataset['statsRoot']]['count'] == '0'
        for field in dataset['aggregateFields']:
            empty_sum = empty.replace('{count}', '{value:' + field + '{total:sum max min}}')
            assert stack.query({'query': empty_sum})[dataset['statsRoot']]['value'] == {'total':None,'max':None,'min':None}
        print('PASS dataset', dataset['name'], 'all fields, large IDs, ownership, soft deletion and aggregate count', flush=True)


def check_relations_and_money(stack):
    stack.reset_rates()
    for root, date, relation, expected in [('timeRecords','date','category','休息'),
                                           ('exerciseRecords','exerciseDate','exerciseType','俯卧撑'),
                                           ('incomeMonths','month','incomeType','工资')]:
        query = '{' + root + '(where:{' + date + ':{_gte:"2026-10-01",_lt:"2026-11-01"},' + relation + ':{name:{_eq:"' + expected + '"}}}){id ' + relation + '{id name}}}'
        rows = stack.query({'query': query})[root]
        assert rows and all(row[relation]['name'] == expected for row in rows)
        assert stack.query({'query': query}, 'user-b')[root] == []
    stats = stack.query({'query':'{eventRecordStats(where:{eventDate:{_gte:"2026-10-01",_lt:"2026-11-01"}}){ticketPrice{sum max min}}}'})
    amount = stats['eventRecordStats']['ticketPrice']
    assert Decimal(amount['sum']) == Decimal('40.01')
    assert Decimal(amount['max']) == Decimal('20.02') and Decimal(amount['min']) == Decimal('19.99')
    salary = stack.query({'query':'{incomeMonthStats(where:{month:{_gte:"2026-10-01",_lt:"2026-11-01"},incomeType:{name:{_eq:"工资"}}}){monthlyAmount{max}}}'})
    assert Decimal(salary['incomeMonthStats']['monthlyAmount']['max']) == Decimal('40.01')
    progress = stack.query({'query':'{exerciseRecordStats(where:{exerciseDate:{_gte:"2026-10-01",_lt:"2026-11-01"}}){exerciseCount{sum max min}}}'})
    assert progress['exerciseRecordStats']['exerciseCount'] == {'sum':'40','max':'26','min':'14'}
    days = stack.query({'query':'{timeRecordStats(where:{date:{_gte:"2026-10-01",_lt:"2026-11-01"},category:{name:{_eq:"休息"}}}){date{countDistinct}}}'})
    assert days['timeRecordStats']['date']['countDistinct'] == '1'
    print('PASS category/type overrides, relationships, exact money, monthly income and target metrics', flush=True)


def check_movie_rankings(stack):
    stack.reset_rates()
    stats_query = 'query Ranking($key:String!){progress:movieRankingStats(where:{rankingListKey:{_eq:$key}}){count}}'
    assert stack.query({'query': stats_query, 'variables': {'key': 'movie_top250'}})['progress']['count'] == '1'
    assert stack.query({'query': stats_query, 'variables': {'key': 'movie_awards'}})['progress']['count'] == '2'
    for qualifier in ['editionKey:{_eq:"prior"}', 'publisherCode:{_eq:"journal"}']:
        query = '{movieRankingEntries(where:{rankingListKey:{_eq:"movie_top250"},' + qualifier + '}){id}}'
        assert stack.query({'query': query})['movieRankingEntries'] == [{'id': '30006'}]
    deleted = '{movieRankingStats(where:{rankingListKey:{_eq:"movie_awards"},editionKey:{_eq:"retired"}}){count}}'
    assert stack.query({'query': deleted})['movieRankingStats']['count'] == '0'
    status, model = request(stack.url + '/api/v1/datasets/movie_ranking', token='user-a')
    assert status == 200 and stack.query({'query': model['data']['queryExample']})['movieRankingEntries'] == [{'id': '30001'}]
    for invalid in ['{movieRankingStats(where:{}){count}}', '{watchedMovieTop250Stats(where:{}){count}}']:
        status, result = request(stack.url + '/graphql', {'query': invalid}, 'user-a')
        assert status == 400, result
    print('PASS reusable movie rankings, required list key, publisher and edition defaults, explicit overrides and executable example', flush=True)


def check_boundaries(stack):
    stack.reset_rates()
    assert request(stack.url + '/api/v1/datasets')[0] == 401
    body = {'query':'{timeRecordStats(where:{date:{_gte:"2026-10-01",_lt:"2026-11-01"}}){count}}'}
    assert request(stack.url + '/api/v1/queries/execute', body, 'user-a')[0] == 200
    movie_goal = {'query': '{progress:movieRankingStats(where:{rankingListKey:{_eq:"movie_top250"}}){count}}'}
    assert stack.query(movie_goal)['progress']['count'] == '1'
    _, catalog = request(stack.url + '/api/v1/datasets', token='user-a')
    assert {'movie', 'movie_ranking', 'income_month'}.issubset(item['name'] for item in catalog['data'])
    status, overview = request(stack.url + '/api/v1/model-overview', token='user-a')
    assert status == 200
    assert [model['name'] for model in overview['data']] == [model['name'] for model in catalog['data']]
    del stack.active_tokens['user-a']
    assert request(stack.url + '/api/v1/model-overview', token='user-a')[0] == 401
    assert request(stack.url + '/api/v1/queries/execute', body, 'user-a')[0] == 401
    stack.active_tokens['user-a'] = USER_A
    for sql in ['UPDATE time_record SET duration_minutes=duration_minutes WHERE false', 'SELECT password FROM sys_user']:
        result = subprocess.run(['docker','exec','-e','PGPASSWORD=fixture-read',stack.postgres,'psql','-h','127.0.0.1','-U','fixture_read','-d','aio_life','-v','ON_ERROR_STOP=1','-c',sql], capture_output=True,text=True)
        assert result.returncode != 0 and ('permission denied' in result.stderr or 'read-only' in result.stderr), result.stderr
    deadline = subprocess.run(['docker','exec','-e','PGPASSWORD=fixture-read',stack.postgres,'psql','-h','127.0.0.1','-U','fixture_read','-d','aio_life','-c','SELECT pg_sleep(6)'],capture_output=True,text=True,timeout=9)
    assert deadline.returncode != 0 and 'statement timeout' in deadline.stderr
    print('PASS authentication, revoked credential, published datasets, readonly columns and timeout', flush=True)


def check_direct_execution(stack):
    stack.reset_rates()

    def admin(sql):
        return docker('exec', '-i', stack.postgres, 'psql', '-v', 'ON_ERROR_STOP=1',
                      '-U', 'postgres', '-d', 'aio_life', '-At', sql=sql)

    assert admin("SELECT DISTINCT usename FROM pg_stat_activity WHERE application_name='aio-life-query'") == 'fixture_read'
    # Long GraphQL names are bound as JSON keys, not truncated to PostgreSQL identifiers.
    alias = 'field_' + 'x' * 80
    criteria = {'date': {'_gte': '2026-10-01', '_lt': '2026-11-01'}}
    query = ('query Test($where:TimeRecordBoolExp!,$order:[TimeRecordOrderBy!]!)'
             '{rows:timeRecords(where:$where,orderBy:$order,limit:1,offset:1){' + alias + ':id}}')
    result = stack.query({'query': query, 'variables': {'where': criteria, 'order': [{'id': 'Desc'}]}})
    assert result == {'rows': [{alias: '9007199254740993'}]}, result
    admin("UPDATE time_record SET title='Alice''s 阅读' WHERE id=9007199254740993")
    criteria['title'] = {'_eq': "Alice's 阅读"}
    body = {'query': 'query T($where:TimeRecordBoolExp!){timeRecords(where:$where){id title}}',
            'variables': {'where': criteria}}
    assert stack.query(body)['timeRecords'] == [{'id': '9007199254740993', 'title': "Alice's 阅读"}]
    amount = '{eventRecords(where:{eventDate:{_gte:"2026-10-01",_lt:"2026-11-01"},ticketPrice:{_gte:"20.00",_lte:"20.02"}}){price:ticketPrice}}'
    assert stack.query({'query': amount}) == {'eventRecords': [{'price': '20.02'}]}
    admin("UPDATE time_record SET description=repeat('字', 340000) WHERE id=9007199254740994")
    large = {'query': '{timeRecords(where:{date:{_gte:"2026-10-01",_lt:"2026-11-01"}}){id description}}'}
    status, response = request(stack.url + '/graphql', large, 'user-a')
    assert status == 503 and 'data' not in response, response.get('errors')
    assert response['errors'][0]['extensions']['code'] == 'UPSTREAM_UNAVAILABLE'
    admin("REVOKE SELECT (title) ON public.time_record FROM fixture_read")
    status, response = request(stack.url + '/graphql', body, 'user-a')
    assert status == 502 and 'data' not in response, response
    assert response['errors'][0]['extensions']['code'] == 'UPSTREAM_QUERY_FAILED'
    assert not any(part in str(response) for part in ['permission', 'Alice', 'title', 'time_record', 'SELECT'])
    admin("GRANT SELECT (title) ON public.time_record TO fixture_read")
    assert len(stack.query(body)['timeRecords']) == 1
    assert not any('Alice' in file.read_text() for file in (stack.base / 'audit').glob('*.jsonl'))
    print('PASS dedicated database role, aliases, pagination, literal binding, numeric filtering, byte limit and permission error recovery', flush=True)


def main():
    with RuntimeStack(fixture(), users=(USER_A, USER_B)) as stack:
        check_rows(stack)
        check_relations_and_money(stack)
        check_movie_rankings(stack)
        check_boundaries(stack)
        check_direct_execution(stack)
        (stack.base / 'result.json').write_text(json.dumps({'result':'passed','datasets':len(DATASETS),'identities':[USER_A,USER_B],'productionDataUsed':False}) + '\n')
        print('PASS formal runtime release acceptance; evidence: ' + str(stack.base), flush=True)


if __name__ == '__main__':
    main()
