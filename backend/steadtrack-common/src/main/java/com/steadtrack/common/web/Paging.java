// SPDX-License-Identifier: MIT
package com.steadtrack.common.web;

/**
 * 分页参数统一校验（D-03）：所有列表接口对 {@code page} / {@code size} 采用同一语义。
 *
 * <p>刻意不做「静默夹紧」：夹紧会掩盖客户端 bug，且不同接口行为不一致会让前端
 * 无法用同一套逻辑处理。非法值一律 400 + 1001，与工作项列表既有行为对齐。</p>
 */
public final class Paging {

    /** 列表类接口的单页上限。 */
    public static final int MAX_SIZE = 100;

    private Paging() {
    }

    /**
     * 校验页码：必须 ≥ 1。
     *
     * @throws BadRequestException 页码非法（1001 / 400）
     */
    public static int page(int page) {
        if (page < 1) {
            throw new BadRequestException("page 必须是不小于 1 的整数");
        }
        return page;
    }

    /**
     * 校验每页条数：必须落在 1–{@code max}。
     *
     * @throws BadRequestException 条数非法（1001 / 400）
     */
    public static int size(int size, int max) {
        if (size < 1 || size > max) {
            throw new BadRequestException("size 必须在 1–" + max + " 之间");
        }
        return size;
    }

    /**
     * 使用默认上限 {@value #MAX_SIZE} 校验每页条数。
     */
    public static int size(int size) {
        return size(size, MAX_SIZE);
    }
}
