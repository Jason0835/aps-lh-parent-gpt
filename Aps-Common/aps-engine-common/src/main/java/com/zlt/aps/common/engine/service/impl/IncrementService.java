package com.zlt.aps.common.engine.service.impl;

import com.ruoyi.common.redis.service.RedisService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.support.atomic.RedisAtomicLong;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;
import java.util.concurrent.TimeUnit;

/**
 * 提供自增长流水号
 */
@Slf4j
public class IncrementService {

    @Resource
    private RedisTemplate redisTemplate;

    /**
     * 根据Key获取流水号
     * @param key
     * @return
     */
    public Long getIncrementNumber(String key){
        RedisAtomicLong entityIdCounter=new RedisAtomicLong(key,redisTemplate.getConnectionFactory());
        Long counter=entityIdCounter.incrementAndGet();
        if ((null == counter || counter.longValue() == 1)) {// 初始设置过期时间
            log.debug("设置过期时间为7天!");
            entityIdCounter.expire(7, TimeUnit.DAYS);// 单位天
        }
        return counter;
    }

    /**
     * 删除key值
     * @param key
     */
    public void delRedisKey(String key){
        redisTemplate.delete(key);
    }

    /**
     * 生成自增长3位长队的序列
     * @param prefix 前缀字符串
     * @return
     */
    public String getSequence3(String prefix) {
        return getSequence(prefix, 3);
    }

    /**
     * 生成自增长4位长队的序列
     * @param prefix
     * @return
     */
    public String getSequence4(String prefix) {
        return getSequence(prefix, 4);
    }

    /**
     * 根据key和前缀获取流水号
     * @param prefix 序列前缀
     * @param numLength  自增长数字的最大位数
     * @return
     */
    public String getSequence(String prefix, Integer numLength){
        if(numLength == null) {
            return null;
        }
        Long sequenceNo = getIncrementNumber(prefix);
        String format = "%0" + numLength +"d";
        return prefix + String.format(format, sequenceNo);
    }

    /**
     * 根据 Key 获取不小于指定最小值的原子自增流水号。
     * 当 Redis 计数器因过期、重启或跨环境重置落后于数据库已有最大序号时，
     * 使用 RedisAtomicLong.addAndGet 原子快进，保证并发安全且不发生撞号。
     *
     * @param key      Redis 计数键
     * @param minValue 允许返回的最小序号
     * @return 不小于 minValue 的原子递增序号
     */
    public Long getIncrementNumberAtLeast(String key, long minValue) {
        RedisAtomicLong entityIdCounter = new RedisAtomicLong(key, redisTemplate.getConnectionFactory());
        Long counter = entityIdCounter.incrementAndGet();
        if (counter == null || counter.longValue() == 1L) {
            log.debug("设置过期时间为7天!");
            entityIdCounter.expire(7, TimeUnit.DAYS);
        }
        if (counter != null && counter.longValue() < minValue) {
            long delta = minValue - counter.longValue();
            log.warn("[自增序号] Redis 计数器落后于最小要求值，自动原子快进: key={}, redisCounter={}, minValue={}",
                    key, counter, minValue);
            counter = entityIdCounter.addAndGet(delta);
            entityIdCounter.expire(7, TimeUnit.DAYS);
        }
        return counter;
    }

    /**
     * 生成不小于指定最小序号的自增长 3 位定长序列。
     *
     * @param prefix   前缀字符串
     * @param minValue 允许返回的最小序号
     * @return 序列字符串
     */
    public String getSequence3AtLeast(String prefix, long minValue) {
        return this.getSequenceAtLeast(prefix, 3, minValue);
    }

    /**
     * 根据 Key、前缀与最小序号获取定长流水号。
     *
     * @param prefix    序列前缀
     * @param numLength 自增长数字的最小定长位数
     * @param minValue  允许返回的最小序号
     * @return 序列字符串
     */
    public String getSequenceAtLeast(String prefix, Integer numLength, long minValue) {
        if (numLength == null) {
            return null;
        }
        Long sequenceNo = this.getIncrementNumberAtLeast(prefix, minValue);
        String format = "%0" + numLength + "d";
        return prefix + String.format(format, sequenceNo);
    }
}
