package com.smartdesk.mapper;

import com.smartdesk.model.SysUser;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/**
 * sys_user 表 MyBatis Mapper。
 */
@Mapper
public interface UserMapper {

    SysUser findByUsername(@Param("username") String username);

    SysUser findById(@Param("id") Long id);

    List<SysUser> findAll();

    int insert(SysUser user);
}
