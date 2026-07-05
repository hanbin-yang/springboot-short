package com.xiandou;

import com.xiandou.utils.lock.RedisLockUtil;
import com.xiandou.utils.lock.VoidSupplier;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

import java.util.concurrent.TimeUnit;

@SpringBootApplication
public class XiandouApplication {
    public static void main(String[] args) {
        SpringApplication.run(XiandouApplication.class, args);
        for (int i = 0; i < 2; i++) {
            int l = i;
            Thread holder = new Thread(() -> {
                RedisLockUtil.executeLock("test111", -1, () -> {
                    System.out.println("redis lock test" + l);
                    return "ok";
                });
            });
            holder.start();
        }
    }
}
