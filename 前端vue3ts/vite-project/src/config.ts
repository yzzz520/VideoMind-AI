/**
 * 前端运行配置。
 * 后端接口就绪后，把 USE_MOCK 改为 false 即可联调（开发态由 Vite proxy 转发 /api）。
 */
export const USE_MOCK = false

export const API_BASE_URL = import.meta.env.VITE_API_BASE_URL ?? '/api'

/** 单文件大小上限：2GB，与后端 spring.servlet.multipart.max-file-size 保持一致 */
export const MAX_FILE_BYTES = 2 * 1024 * 1024 * 1024

/** 允许上传的媒体后缀 */
export const ACCEPTED_EXTENSIONS = ['mp4', 'mov', 'mkv', 'mp3', 'wav', 'm4a']
