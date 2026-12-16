package com.wechat.sync.server.subscription.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.wechat.sync.server.relation.entity.WxContactEntity;
import com.wechat.sync.server.relation.entity.WxConversationEntity;
import com.wechat.sync.server.relation.entity.WxGroupEntity;
import com.wechat.sync.server.relation.mapper.WxContactMapper;
import com.wechat.sync.server.relation.mapper.WxConversationMapper;
import com.wechat.sync.server.relation.mapper.WxGroupMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * 会话名称目录的装载（{@link ChatDirectory} 的唯一来源）：三条显式列查询——联系人的昵称与备注、群的群名、
 * 会话行的显示名，都只要未删除的行。跟随订阅快照刷新（30 秒一次，外加订阅增删改之后的一次即时刷新），
 * 所以通讯录里改了备注、新同步到一个群，最迟半个刷新周期后就能被「按名称订阅」的条件认出来。
 *
 * <p>三条查询都只取名称相关的几列（不碰头像地址、描述、attributes 这些大字段）；行数是通讯录量级，
 * 全量载入内存。DB 读失败直接上抛：刷新线程保留上一份快照（刷新失败不空窗，§3.3）。
 */
@Component
@RequiredArgsConstructor
public class ChatDirectoryLoader {

    private final WxContactMapper contactMapper;
    private final WxGroupMapper groupMapper;
    private final WxConversationMapper conversationMapper;

    public ChatDirectory load() {
        List<ChatDirectory.Entry> entries = new ArrayList<>();
        for (WxContactEntity row : contactMapper.selectList(new LambdaQueryWrapper<WxContactEntity>()
                .select(WxContactEntity::getAccount, WxContactEntity::getUsername,
                        WxContactEntity::getNickName, WxContactEntity::getRemark)
                .eq(WxContactEntity::getIsDeleted, 0))) {
            entries.add(new ChatDirectory.Entry(row.getAccount(), row.getUsername(),
                    names(row.getNickName()), names(row.getRemark())));
        }
        for (WxGroupEntity row : groupMapper.selectList(new LambdaQueryWrapper<WxGroupEntity>()
                .select(WxGroupEntity::getAccount, WxGroupEntity::getUsername, WxGroupEntity::getDisplayName)
                .eq(WxGroupEntity::getIsDeleted, 0))) {
            entries.add(new ChatDirectory.Entry(row.getAccount(), row.getUsername(), names(row.getDisplayName()), List.of()));
        }
        for (WxConversationEntity row : conversationMapper.selectList(new LambdaQueryWrapper<WxConversationEntity>()
                .select(WxConversationEntity::getAccount, WxConversationEntity::getUsername,
                        WxConversationEntity::getDisplayName)
                .eq(WxConversationEntity::getIsDeleted, 0))) {
            // 会话行的显示名（口径「备注 or 昵称 or 用户名」）也是这个名字的一个来源：只上报了会话层、
            // 没上报联系人的客户端，名字只在这里有
            entries.add(new ChatDirectory.Entry(row.getAccount(), row.getUsername(), names(row.getDisplayName()), List.of()));
        }
        return ChatDirectory.of(entries);
    }

    private static List<String> names(String value) {
        return value == null || value.isBlank() ? List.of() : List.of(value.trim());
    }
}
