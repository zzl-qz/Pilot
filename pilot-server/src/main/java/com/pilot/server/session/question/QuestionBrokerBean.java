package com.pilot.server.session.question;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.pilot.core.tool.runtime.QuestionBroker;

/** 注册提问代理 Bean，桥接工具提问挂起与前端应答提交 */
@Configuration
public class QuestionBrokerBean {

    @Bean
    QuestionBroker questionBroker() {
        return new QuestionBroker();
    }
}
