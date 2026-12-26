-- 仅由 test_e2e.sh 在本轮临时库执行。用户由 JUnit 经 UserMapper 创建。
-- 同一时段，A 有三条、B 有四条。最后两行分别为软删除、日期上界。
CREATE TEMP TABLE sample AS
SELECT uid, tag, id_base+n AS id, tag||n AS title, amount+n AS value,
       CASE n WHEN 1 THEN 8100 WHEN 2 THEN own WHEN 3 THEN other ELSE 8103 END AS category,
       CASE WHEN n=6 THEN DATE '2026-04-01' ELSE DATE '2026-02-01' END AS day,
       (n=5)::int AS deleted, n
FROM (VALUES (9007199254740992,'A',7100,10,8101,8102),
             (9007199254740993,'B',7200,20,8102,8101)) u(uid,tag,id_base,amount,own,other)
CROSS JOIN generate_series(1,6) n WHERE tag='B' OR n<>4;

-- 公共模板、本人覆盖、用户私有分类、失效覆盖、未覆盖公共分类。
INSERT INTO time_tracker_category(id,user_id,template_id,name,is_deleted) VALUES
 (8100,NULL,NULL,'base',0), (8101,9007199254740992,NULL,'A-private',0),
 (8102,9007199254740993,NULL,'B-private',0), (8103,NULL,NULL,'public',0),
 (8104,9007199254740992,8100,'A-override',0), (8105,9007199254740993,8100,'B-override',0),
 (8106,9007199254740992,8100,'deleted',1);
INSERT INTO user_dict_data(id,user_id,template_id,dict_type,dict_label,is_deleted)
SELECT id,user_id,template_id,'exercise_type',name,is_deleted
FROM time_tracker_category WHERE id BETWEEN 8100 AND 8106;
INSERT INTO user_dict_data(id,user_id,template_id,dict_type,dict_label,is_deleted,is_readonly)
SELECT id+100,user_id,template_id+100,'income_type',name,is_deleted,(id=8103)::int
FROM time_tracker_category WHERE id BETWEEN 8100 AND 8106;
INSERT INTO user_dict_data(id,user_id,template_id,dict_type,dict_label)
VALUES (8207,9007199254740992,8203,'income_type','ignored');

INSERT INTO time_record(id,user_id,category_id,date,start_minute,end_minute,duration_minutes,title,is_deleted)
SELECT id,uid,category,day,60*n,60*n+value-1,value,title,deleted FROM sample;
INSERT INTO exercise_record(id,user_id,exercise_type_id,exercise_date,exercise_count,description,is_deleted)
SELECT id,uid,category,day,value,title,deleted FROM sample;
INSERT INTO read_record(id,user_id,title,type,current_progress,create_time,is_deleted)
SELECT id,uid,title,1,value,day,deleted FROM sample;
INSERT INTO b_video(id,user_id,title,url,duration_seconds,watched_duration_seconds,create_time,is_deleted)
SELECT id,uid,title,'https://example.invalid/'||title,100,value,day,deleted FROM sample;
INSERT INTO event_record(id,user_id,title,event_type,event_date,city,venue,ticket_price,duration_minutes,is_deleted)
SELECT id,uid,title,'concert',day,'city','venue',value+0.09,value,deleted FROM sample;

-- 同类型同月两笔、次月一笔，税额不应扣减。另有私有类型、跨用户失效关系和只读公共类型。
INSERT INTO income(id,user_id,income_type_id,income_date,gross_amount,tax_amount,is_deleted)
SELECT id,uid,category+100,day,value+0.09,1,deleted FROM sample;
INSERT INTO income(id,user_id,income_type_id,income_date,gross_amount,is_deleted) VALUES
 (7301,9007199254740992,8200,'2026-02-28',1.02,0),
 (7302,9007199254740993,8200,'2026-02-28',2.03,0),
 (7303,9007199254740992,8200,'2026-03-01',31.33,0),
 (7304,9007199254740993,8200,'2026-03-01',41.44,0),
 (7305,9007199254740992,8203,'2026-02-01',14.09,0);

-- 两人都看过第一部，各看过一部独有作品。重复观看、未完成和已删除记录不得增加榜单计数。
INSERT INTO ranking_list(id,name,publisher_code,list_key,edition_key)
VALUES (8400,'synthetic','douban','isolation','current'), (8401,'archive','douban','isolation','old');
INSERT INTO creative_work(id,kind,title,platform,resource_type,external_key)
SELECT 8300+n,'film','public-'||n,'douban','movie_subject',(9700000+n)::text FROM generate_series(1,5) n;
INSERT INTO ranking_list_item(id,ranking_list_id,creative_work_id,rank,sort_order)
SELECT 8500+n,8400,8300+n,n,n FROM generate_series(1,5) n;
INSERT INTO ranking_list_item(id,ranking_list_id,creative_work_id,rank,sort_order)
VALUES (8506,8401,8301,10,10);
INSERT INTO movie(id,user_id,title,type,status,url,create_time,is_deleted)
SELECT id,uid,title,1,CASE WHEN n=3 THEN 'in_progress' ELSE 'completed' END,
       'https://movie.douban.com/subject/' ||
       CASE WHEN n=2 AND tag='A' THEN '9700002' WHEN n=2 THEN '9700003'
            WHEN n=3 THEN '9700004' WHEN n=5 THEN '9700005' ELSE '9700001' END || '/',
       day,deleted FROM sample;
