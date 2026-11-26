package com.smartdesk.mapper;

import com.smartdesk.model.KbDoc;
import com.smartdesk.model.KbDocStatus;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/**
 * kb_doc 表 MyBatis Mapper。
 */
@Mapper
public interface KbDocMapper {

    int insert(KbDoc doc);

    KbDoc findById(@Param("id") Long id);

    List<KbDoc> findList(@Param("status") KbDocStatus status);

    int updateStatus(
            @Param("id") Long id,
            @Param("status") KbDocStatus status,
            @Param("updatedBy") Long updatedBy
    );
}
