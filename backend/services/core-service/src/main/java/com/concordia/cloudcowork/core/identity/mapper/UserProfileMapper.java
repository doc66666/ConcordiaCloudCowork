package com.concordia.cloudcowork.core.identity.mapper;

import com.concordia.cloudcowork.core.identity.model.dto.UserProfileDto;
import org.apache.ibatis.annotations.*;
import java.util.List;

@Mapper
public interface UserProfileMapper {
    @Select("""
        <script>
        SELECT u.id::text AS id,u.display_name,u.email FROM core.app_user u
        WHERE u.id IN <foreach collection="ids" item="id" open="(" separator="," close=")">#{id}</foreach>
        <if test="workspaceId != null">
          AND EXISTS (SELECT 1 FROM core.workspace_member m WHERE m.workspace_id=#{workspaceId}
            AND m.user_id=u.id AND m.status IN ('ACTIVE','SUSPENDED'))
        </if>
        </script>
        """)
    List<UserProfileDto> findProfiles(@Param("ids") List<Long> ids, @Param("workspaceId") Long workspaceId);
}
