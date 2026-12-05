package com.notelab.service;

import com.notelab.dao.CommunityDao;

import java.util.Map;

/** 社区板块查询，供管理接口和种子导入共用。 */
public final class CommunityBoardService {

    private CommunityBoardService() {}

    public static Map<String, Object> findBySlug(String slug) {
        return CommunityDao.getBoardBySlug(slug);
    }
}
