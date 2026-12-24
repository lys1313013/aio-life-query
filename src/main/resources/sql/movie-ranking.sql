-- 每个榜单期次按用户和已完成作品去重。
SELECT DISTINCT w.id, w.title, i.rank, l.list_key, l.publisher_code, l.edition_key, m.user_id, m.is_deleted
FROM public.ranking_list l
JOIN public.ranking_list_item i ON i.ranking_list_id = l.id AND i.is_deleted = 0
JOIN public.creative_work w ON w.id = i.creative_work_id AND w.is_deleted = 0
    AND w.platform = 'douban' AND w.resource_type = 'movie_subject'
JOIN public.movie m ON m.platform = w.platform AND m.external_key = w.external_key
    AND m.is_deleted = 0 AND m.status = 'completed'
WHERE l.is_deleted = 0 AND m.user_id = CAST(#{userId} AS bigint)
