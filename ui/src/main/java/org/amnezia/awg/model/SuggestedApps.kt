/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.model

/**
 * Apps that work best on the local network, so in "all apps except" mode they skip the tunnel by default.
 * Exact package names only: a broad prefix would also catch international editions (for example
 * com.ss.android.ugc.trill), which should stay in the tunnel.
 */
object SuggestedApps {
    val packages: Set<String> = setOf(
        // Messaging, social, news
        "com.tencent.mm", "com.tencent.mobileqq", "com.tencent.tim", "com.tencent.wework",
        "com.alibaba.android.rimet", "com.ss.android.lark", "com.tencent.wemeet.app",
        "com.sina.weibo", "com.xingin.xhs", "com.zhihu.android", "com.douban.frodo", "com.baidu.tieba",
        "com.ss.android.ugc.aweme", "com.ss.android.ugc.aweme.lite", "com.smile.gifmaker", "com.kuaishou.nebula",
        "tv.danmaku.bili", "com.ss.android.article.news", "com.ss.android.article.lite",
        "com.ss.android.article.video", "com.tencent.news", "com.netease.newsreader.activity",
        "com.tencent.androidqqmail", "com.netease.mail",
        // Payments, banks, brokers
        "com.eg.android.AlipayGphone", "com.unionpay", "cmb.pb", "com.cmbchina.ccd.pluto.cmbActivity",
        "com.icbc", "com.chinamworld.main", "com.android.bankabc", "com.chinamworld.bocmbci",
        "com.bankcomm.Bankcomm", "com.yitong.mbank.psbc", "com.ecitic.bank.mobile", "com.webank.wemoney",
        "com.pingan.paces.ccms", "com.jd.jrapp", "com.eastmoney.android.berlin", "com.hexin.plat.android",
        // Shopping, food, local services
        "com.taobao.taobao", "com.taobao.idlefish", "com.tmall.wireless", "com.taobao.litetao",
        "com.alibaba.wireless", "com.jingdong.app.mall", "com.xunmeng.pinduoduo", "com.achievo.vipshop",
        "com.suning.mobile.ebuy", "com.shizhuang.duapp", "com.wudaokou.hippo",
        "com.sankuai.meituan", "com.sankuai.meituan.takeoutnew", "me.ele", "com.dianping.v1",
        "com.yek.android.kfc.activitys", "com.mcdonalds.gma.cn", "com.lucky.luckyclient", "com.starbucks.cn",
        "com.sf.activity", "com.cainiao.wireless", "com.wuba", "com.lianjia.beike", "com.anjuke.android.app",
        "com.hpbr.bosszhipin", "com.xiaomi.smarthome",
        // Travel, maps
        "com.sdu.didi.psnger", "com.didapinche.booking", "com.jingyao.easybike", "com.autonavi.minimap",
        "com.baidu.BaiduMap", "com.tencent.map", "ctrip.android.view", "com.Qunar", "com.MobileTicket",
        "com.taobao.trip", "com.tongcheng.android",
        // Video, music, games, reading
        "com.tencent.qqlive", "com.qiyi.video", "com.youku.phone", "com.hunantv.imgo.activity",
        "com.tencent.qqmusic", "com.netease.cloudmusic", "com.kugou.android", "cn.kuwo.player",
        "com.ximalaya.ting.android", "com.duowan.kiwi", "air.tv.douyu.android", "com.tencent.karaoke",
        "com.taobao.movie.android", "com.sankuai.movie", "com.tencent.weread",
        "com.tencent.tmgp.sgame", "com.tencent.tmgp.pubgmhd", "com.miHoYo.Yuanshen",
        // Browsers, tools, carriers, government
        "com.baidu.searchbox", "com.baidu.netdisk", "com.UCMobile", "com.quark.browser", "com.tencent.mtt",
        "com.alicloud.databox", "com.youdao.dict", "com.mt.mtxx.mtxx", "com.lemon.lv", "com.coolapk.market",
        "com.tencent.android.qqdownloader", "com.greenpoint.android.mc10086.activity",
        "com.sinovatech.unicom.ui", "com.ct.client", "cn.gov.tax.its", "com.cnspeedtest.globalspeed",
        "com.larus.nova", "com.iflytek.translateapp", "com.lolaage.tbulu.tools",
        // Home, devices, logistics
        "com.qinlin.edoor", "com.xgimi.zhushou", "com.FarDriver.MotorNet", "com.lalamove.huolala.client",
    )
}
