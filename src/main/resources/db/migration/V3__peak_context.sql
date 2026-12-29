-- 單次模型呼叫最大的輸入，用來觀察上下文有沒有膨脹
alter table assessment add column peak_input_tokens int;
