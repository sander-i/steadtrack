// SPDX-License-Identifier: MIT
package com.steadtrack.common.mybatis.typehandler;

import java.sql.CallableStatement;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import org.apache.ibatis.type.BaseTypeHandler;
import org.apache.ibatis.type.JdbcType;
import org.apache.ibatis.type.MappedJdbcTypes;
import org.apache.ibatis.type.MappedTypes;

/**
 * {@code text[]} ↔ {@link String} 数组（PostgreSQL 数组列）。
 *
 * <p>P0 未使用；P3 工作项 {@code labels} 列需要，此处预置以免届时再改 MyBatis 配置。</p>
 */
@MappedTypes(String[].class)
@MappedJdbcTypes(JdbcType.ARRAY)
public class StringArrayTypeHandler extends BaseTypeHandler<String[]> {

    @Override
    public void setNonNullParameter(PreparedStatement ps, int i, String[] parameter,
            JdbcType jdbcType) throws SQLException {
        ps.setArray(i, ps.getConnection().createArrayOf("text", parameter));
    }

    @Override
    public String[] getNullableResult(ResultSet rs, String columnName) throws SQLException {
        return toArray(rs.getArray(columnName));
    }

    @Override
    public String[] getNullableResult(ResultSet rs, int columnIndex) throws SQLException {
        return toArray(rs.getArray(columnIndex));
    }

    @Override
    public String[] getNullableResult(CallableStatement cs, int columnIndex) throws SQLException {
        return toArray(cs.getArray(columnIndex));
    }

    private static String[] toArray(java.sql.Array sqlArray) throws SQLException {
        if (sqlArray == null) {
            return new String[0];
        }
        Object raw = sqlArray.getArray();
        if (raw instanceof String[] strings) {
            return strings;
        }
        Object[] objects = (Object[]) raw;
        String[] result = new String[objects.length];
        for (int i = 0; i < objects.length; i++) {
            result[i] = objects[i] == null ? null : objects[i].toString();
        }
        return result;
    }

    /** 避免未使用告警。 */
    @SuppressWarnings("unused")
    private static final int UNUSED = Types.ARRAY;
}
