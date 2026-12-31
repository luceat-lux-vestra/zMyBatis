package com.algorist.zMyBatis.mybatis.parity;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import org.apache.ibatis.annotations.Param;

public interface OracleParameterMapper {
    final class PrimitiveFields {
        public boolean enabled;
        public byte code;
        public short rank;
        public int count;
        public long total;
        public float weight;
        public double price;
        public char letter;
    }

    Object scalar(Long value);
    Object multiple(@Param("id") Long id, @Param("name") String name);
    Object untyped(Object data);
    Object object(HistoricalProduct product);
    Object map(Map<String, Object> value);
    Object list(List<Long> ids);
    Object collection(Collection<Long> ids);
    Object array(Long[] ids);
    Object bytes(byte[] ids);
    Object namedBytes(@Param("ids") byte[] ids);
}
