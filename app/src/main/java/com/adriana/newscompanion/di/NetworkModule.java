package com.adriana.newscompanion.di;

import java.util.concurrent.TimeUnit;
import javax.inject.Singleton;

import dagger.Module;
import dagger.Provides;
import dagger.hilt.InstallIn;
import dagger.hilt.components.SingletonComponent;
import com.adriana.newscompanion.data.deepseek.DeepSeekApiService;
import com.adriana.newscompanion.data.repository.TranslationRepository;
import com.adriana.newscompanion.data.sharedpreferences.SharedPreferencesRepository;

import okhttp3.OkHttpClient;
import okhttp3.logging.HttpLoggingInterceptor;
import retrofit2.Retrofit;
import retrofit2.adapter.rxjava3.RxJava3CallAdapterFactory;
import retrofit2.converter.gson.GsonConverterFactory;
import com.adriana.newscompanion.BuildConfig;

@Module
@InstallIn(SingletonComponent.class)
public class NetworkModule {

    private static final String GROQ_API_BASE_URL = "https://api.groq.com/openai/v1/";

    @Provides
    @Singleton
    public OkHttpClient provideOkHttpClient(SharedPreferencesRepository sharedPreferencesRepository) {
        HttpLoggingInterceptor logging = new HttpLoggingInterceptor();
        logging.setLevel(HttpLoggingInterceptor.Level.NONE);

        // Native Gemini auth: ?key= query param, not Bearer header
        okhttp3.Interceptor apiKeyInterceptor = chain -> {
            String userKey = sharedPreferencesRepository.getUserApiKey();
            String apiKey = (userKey != null && !userKey.trim().isEmpty())
                    ? userKey.trim()
                    : BuildConfig.GROQ_API_KEY;
            okhttp3.Request request = chain.request().newBuilder()
                    .addHeader("Authorization", "Bearer " + apiKey)
                    .build();
            return chain.proceed(request);
        };

        return new OkHttpClient.Builder()
                .connectTimeout(60, TimeUnit.SECONDS)
                .readTimeout(120, TimeUnit.SECONDS)
                .writeTimeout(60, TimeUnit.SECONDS)
                .addInterceptor(apiKeyInterceptor)
                .addInterceptor(logging)
                .protocols(java.util.Collections.singletonList(okhttp3.Protocol.HTTP_1_1))
                .build();
    }

    @Provides
    @Singleton
    public Retrofit provideRetrofit(OkHttpClient okHttpClient) {
        return new Retrofit.Builder()
                .baseUrl(GROQ_API_BASE_URL)
                .client(okHttpClient)
                .addConverterFactory(GsonConverterFactory.create())
                .addCallAdapterFactory(RxJava3CallAdapterFactory.create())
                .build();
    }

    @Provides
    @Singleton
    public DeepSeekApiService provideDeepSeekApiService(Retrofit retrofit) {
        return retrofit.create(DeepSeekApiService.class);
    }

    @Provides
    @Singleton
    public static TranslationRepository provideTranslationRepository(
            DeepSeekApiService deepSeekApiService,
            SharedPreferencesRepository sharedPreferencesRepository) {
        return new TranslationRepository(deepSeekApiService, sharedPreferencesRepository);
    }
}