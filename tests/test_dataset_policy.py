import json
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]
RESOURCES = ROOT / 'src/main/resources'
DATASETS = json.loads((RESOURCES / 'datasets.json').read_text())
RELATIONS = json.loads((RESOURCES / 'relationships.json').read_text())


class DatasetPolicyTest(unittest.TestCase):
    def test_published_datasets_and_exact_field_grants(self):
        expected = {'time_record', 'exercise_record', 'read_record', 'movie', 'movie_ranking',
                    'b_video', 'event_record', 'income_month'}
        self.assertEqual(expected, {item['name'] for item in DATASETS})
        self.assertEqual(len(expected), len(DATASETS))
        grants = (ROOT / 'deploy/readonly-account.sql.example').read_text()
        for dataset in DATASETS:
            with self.subTest(dataset=dataset['name']):
                fields = dataset['fields']
                self.assertEqual(fields['userId']['column'], 'user_id')
                self.assertEqual(fields['isDeleted']['column'], 'is_deleted')
                self.assertTrue(set(dataset['orderFields']).issubset(fields))
                self.assertIn('id', dataset['orderFields'])
                self.assertTrue(set(dataset['rangeFields']).issubset(dataset['orderFields']))
                self.assertTrue(set(dataset['aggregateFields']).issubset(fields))
                self.assertTrue(set(dataset.get('distinctFields', [])).issubset(fields))
                for field in fields.values():
                    self.assertRegex(field['column'], r'^[a-z][a-z0-9_]*$')
                if dataset.get('nativeSql'):
                    sql = (RESOURCES / dataset['nativeSql']).read_text()
                    self.assertIn('user_id = CAST(#{userId} AS bigint)', sql)
                    self.assertIn('is_deleted = 0', sql)
                else:
                    columns = ', '.join(field['column'] for field in fields.values())
                    self.assertIn(f"GRANT SELECT ({columns})\n  ON public.{dataset['name']} TO aio_query_read;", grants)
        self.assertNotRegex(grants, r'(?i)GRANT (?!USAGE ON SCHEMA public|SELECT \()')
        self.assertEqual({'movie_ranking', 'income_month'}, {d['name'] for d in DATASETS if d.get('nativeSql')})

    def test_relationships_are_scoped_and_only_publish_id_and_name(self):
        self.assertEqual({'time_record', 'exercise_record', 'income_month'}, set(RELATIONS))
        for dataset, relations in RELATIONS.items():
            for name, relation in relations.items():
                with self.subTest(dataset=dataset, relation=name):
                    self.assertEqual({'id', 'name'}, set(relation['outputFields']))
                    self.assertEqual(set(relation['outputFields']), set(relation['fields']))
                    sql = (RESOURCES / relation['nativeSql']).read_text()
                    self.assertIn('o.user_id = r.user_id', sql)
                    self.assertRegex(sql, r'([cd])\.user_id IS NULL OR \1\.user_id = r\.user_id')
                    self.assertRegex(sql, r'([cd])\.template_id IS NULL AND \1\.is_deleted = 0')
                    if name != 'category':
                        self.assertIn('d.is_readonly = 0', sql)
                        self.assertIn('o.dict_type = d.dict_type', sql)
