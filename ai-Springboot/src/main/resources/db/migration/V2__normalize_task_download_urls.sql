-- 将历史任务结果中的服务器本地路径替换为浏览器可访问的 API 地址。
UPDATE `translate_task`
SET `result_json` = JSON_REMOVE(
    JSON_SET(
        `result_json`,
        '$.downloads.srt', CONCAT('/api/tasks/', `task_id`, '/subtitles?format=srt'),
        '$.downloads.vtt', CONCAT('/api/tasks/', `task_id`, '/subtitles?format=vtt'),
        '$.downloads.json', CONCAT('/api/tasks/', `task_id`, '/subtitles?format=json')
    ),
    '$.downloads.targetSrt',
    '$.downloads.targetVtt'
)
WHERE `result_json` IS NOT NULL;
