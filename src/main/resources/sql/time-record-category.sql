-- 只解析当前记录可见的分类，按当前用户的最新有效覆盖取名。
SELECT c.id,
       COALESCE((SELECT o.name
                 FROM public.time_tracker_category o
                 WHERE o.user_id = r.user_id AND o.template_id = c.id
                   AND o.is_deleted = 0
                 ORDER BY o.id DESC LIMIT 1), c.name) AS name
FROM public.time_tracker_category c
WHERE c.id = r.category_id
  AND (c.user_id IS NULL OR c.user_id = r.user_id)
  AND c.template_id IS NULL AND c.is_deleted = 0
