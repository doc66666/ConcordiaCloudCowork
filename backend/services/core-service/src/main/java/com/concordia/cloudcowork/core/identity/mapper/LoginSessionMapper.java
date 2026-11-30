package com.concordia.cloudcowork.core.identity.mapper;

import com.concordia.cloudcowork.core.identity.model.entity.LoginSession;
import org.apache.ibatis.annotations.*;
import java.time.Instant;

@Mapper
public interface LoginSessionMapper {
    @Insert("INSERT INTO core.login_session(id,user_id,expires_at) VALUES (CAST(#{id} AS uuid),#{userId},#{expiresAt})")
    int insert(@Param("id") String id, @Param("userId") long userId, @Param("expiresAt") Instant expiresAt);
    @Select("SELECT id::text, user_id, expires_at, revoked_at FROM core.login_session WHERE id=CAST(#{id} AS uuid)")
    LoginSession find(String id);
    @Select("SELECT id::text, user_id, expires_at, revoked_at FROM core.login_session WHERE id=CAST(#{id} AS uuid) FOR UPDATE")
    LoginSession lock(String id);
    @Update("UPDATE core.login_session SET expires_at=#{expiresAt} WHERE id=CAST(#{id} AS uuid) AND revoked_at IS NULL")
    int extend(@Param("id") String id, @Param("expiresAt") Instant expiresAt);
    @Update("UPDATE core.login_session SET revoked_at=#{now} WHERE id=CAST(#{id} AS uuid) AND revoked_at IS NULL")
    int revoke(@Param("id") String id, @Param("now") Instant now);
}
