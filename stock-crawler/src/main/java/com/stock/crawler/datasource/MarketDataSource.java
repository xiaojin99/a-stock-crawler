package com.stock.crawler.datasource;

import com.stock.crawler.model.KLineData;
import com.stock.crawler.model.StockQuote;
import com.stock.crawler.util.CrawlerRequestPolicy;

import java.util.List;

/**
 * 行情数据源接口
 */
public interface MarketDataSource {

    /**
     * 获取数据源名称
     */
    String getName();

    /**
     * 批量获取实时行情
     *
     * @param stockCodes 股票代码列表（带前缀，如 sh600519, sz000001）
     * @return 行情列表
     */
    List<StockQuote> getRealTimeQuotes(List<String> stockCodes);

    /**
     * 获取K线数据
     *
     * @param stockCode 股票代码
     * @param period    数据源直接支持的周期（day/week/month/year）
     * @param days      天数
     * @return K线数据列表
     */
    List<KLineData> getKLineData(String stockCode, String period, int days);

    /** Budget-aware entry point. Custom adapters must override to bound their own I/O. */
    default List<KLineData> getKLineData(String stockCode, String period, int days, CrawlerRequestPolicy policy) {
        return getKLineData(stockCode, period, days);
    }

    /**
     * 是否支持实时行情。
     */
    default boolean supportsRealTimeQuotes() {
        return true;
    }

    /**
     * 是否支持指定证券的 K 线；编排层在消耗数据源额度前检查。
     */
    default boolean supportsKLine(String stockCode, String period) {
        return supportsKLinePeriod(period);
    }

    /**
     * 是否直接支持指定 K 线周期。编排层可基于日 K 聚合其他周期。
     */
    default boolean supportsKLinePeriod(String period) {
        return true;
    }

    /**
     * 单次日 K 请求的客户端上限；返回值不保证历史覆盖完整。
     * 编排层和直接适配器均须遵守。默认沿用聚合器的总预算。
     */
    default int maxDailyKLineBars() {
        return 13_000;
    }

    /**
     * 搜索股票
     *
     * @param keyword 关键词
     * @return 股票列表
     */
    List<StockQuote> searchStock(String keyword);

    /**
     * 检查数据源是否可用
     */
    boolean isAvailable();

    /**
     * 获取优先级（数字越小优先级越高）
     */
    default int getPriority() {
        return 100;
    }
}
