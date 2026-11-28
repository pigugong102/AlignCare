/**
 * ===================================================================================
 * [AlignCare] Firebase Cloud Client 공개 설정 (유저 배포용)
 * 
 * [보안 안내]
 * - 이 설정값(apiKey, projectId 등)은 Firebase 클라이언트 공개 키로, 유저에게 노출되어도 무방합니다.
 * - 데이터 보호는 서버 측 'Firebase Security Rules(firestore.rules)'에 의해 완벽하게 보장됩니다.
 * - 관리자 권한 키(Service Account JSON)는 절대로 클라이언트에 포함되지 않습니다.
 * ===================================================================================
 */

const DEFAULT_FIREBASE_CONFIG = {
    apiKey: "",
    authDomain: "",
    projectId: "",
    storageBucket: "",
    messagingSenderId: "",
    appId: ""
};

class AlignCareFirebaseManager {
    constructor() {
        this.isInitialized = false;
        this.auth = null;
        this.db = null;
        this.persistenceApps = new Set();
        this.config = this.loadConfig();
    }

    loadConfig() {
        try {
            const saved = localStorage.getItem('aligncare_firebase_web_config');
            if (saved) {
                return JSON.parse(saved);
            }
        } catch (e) {
            console.warn('[Firebase] 저장된 웹 설정 로드 실패:', e);
        }
        return { ...DEFAULT_FIREBASE_CONFIG };
    }

    saveConfig(newConfig) {
        this.config = { ...this.config, ...newConfig };
        localStorage.setItem('aligncare_firebase_web_config', JSON.stringify(this.config));
        return this.init();
    }

    hasValidConfig() {
        return !!(this.config && this.config.apiKey && this.config.projectId && this.config.apiKey.length > 5);
    }

    init() {
        if (!this.hasValidConfig()) {
            console.info('[Firebase] 유효한 Firebase 웹 설정(apiKey, projectId)이 등록되지 않아 로컬 모드로 작동합니다.');
            this.isInitialized = false;
            this.auth = null;
            this.db = null;
            return false;
        }

        try {
            if (typeof firebase === 'undefined') {
                console.warn('[Firebase] Firebase SDK 스크립트가 아직 로드되지 않았습니다.');
                return false;
            }

            let app = null;
            if (!firebase.apps.length) {
                app = firebase.initializeApp(this.config);
            } else {
                const defaultApp = firebase.app();
                const opts = defaultApp && defaultApp.options ? defaultApp.options : {};
                if (opts.apiKey === this.config.apiKey && opts.projectId === this.config.projectId) {
                    app = defaultApp;
                } else {
                    const appName = `aligncare_${String(this.config.projectId || '').trim()}_${String(this.config.apiKey || '').slice(-6)}`;
                    app = firebase.apps.find(a => a.name === appName) || firebase.initializeApp(this.config, appName);
                }
            }

            this.auth = app.auth();
            this.db = app.firestore();

            // 오프라인 로컬 캐시 지속성(Persistence) 활성화 (네트워크 끊김 대비)
            if (!this.persistenceApps.has(app.name)) {
                this.persistenceApps.add(app.name);
                this.db.enablePersistence({ synchronizeTabs: true }).catch(err => {
                    if (err.code !== 'failed-precondition' && err.code !== 'unimplemented') {
                        console.debug('[Firebase] Persistence note:', err.message);
                    }
                });
            }

            this.isInitialized = true;
            console.info('[Firebase] Firebase Client SDK 초기화 성공! (프로젝트:', this.config.projectId, ')');
            return true;
        } catch (err) {
            console.error('[Firebase] Client SDK 초기화 오류:', err);
            this.isInitialized = false;
            this.auth = null;
            this.db = null;
            return false;
        }
    }
}

// 전역 싱글톤 인스턴스 등록
window.fbManager = new AlignCareFirebaseManager();
